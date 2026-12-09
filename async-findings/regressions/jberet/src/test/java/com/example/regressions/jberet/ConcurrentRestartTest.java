package com.example.regressions.jberet;

// caught-by #1904: SPEC RunOutcomes.assertRunAtMostOnce

import jakarta.batch.operations.JobExecutionNotMostRecentException;
import jakarta.batch.operations.JobOperator;
import jakarta.batch.runtime.BatchRuntime;
import jakarta.batch.runtime.BatchStatus;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.RunOutcomes;

import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static com.example.regressions.jberet.Runs.causeChain;
import static com.example.regressions.jberet.Runs.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JBeret 3.2.0.Final: two concurrent {@code JobOperator.restart} calls on one failed job execution
 * are both accepted, so the job instance runs to completion twice (async-findings report 64, #1904;
 * the report saw 44 to 50 of 50 instances completed twice with two callers). The Jakarta Batch API
 * refuses a restart of an execution that is no longer the most recent of its instance with
 * {@code JobExecutionNotMostRecentException}, and does so when the two calls come one after the
 * other. {@code AbstractJobOperator.restart} reads the old execution's status, which stays
 * {@code FAILED}, and {@code restartFailedOrStopped} checks that it is still the most recent
 * execution and then creates the new one, with no lock or transaction spanning the check and the
 * insert.
 *
 * <p>Each round has a job instance of its own whose first execution failed. Its two workers meet at
 * a rendezvous and restart that execution at once, then wait for what they started. The invariant:
 * the instance completes at most once, and once when a restart was accepted, which
 * {@link RunOutcomes#assertRunAtMostOnce()} checks with each restart as a submission and each
 * completed step as a run (#1939). The runner
 * stops at the first failing round, so the 20-round cap costs time only when the defect does not
 * show. The twin makes the two restarts under one lock, so the second sees the first's execution
 * and is refused, and passes the same check in every round.
 */
class ConcurrentRestartTest {

    private static final JobOperator OPERATOR = BatchRuntime.getJobOperator();

    /** One round's failed execution and its job instance. */
    private record Round(long failed, long instance) {
    }

    private static Properties fail(boolean fail) {
        Properties parameters = new Properties();
        parameters.setProperty("fail", Boolean.toString(fail));
        return parameters;
    }

    private static Round newRound(int n) {
        long failed = OPERATOR.start("settle", fail(true));
        BatchStatus status = await(failed);
        if (status != BatchStatus.FAILED) {
            throw new IllegalStateException("the first execution of round " + n + " ended " + status + ", not FAILED");
        }
        return new Round(failed, OPERATOR.getJobInstance(failed).getInstanceId());
    }

    /** Waits up to 30 seconds for an execution to end and returns how it ended. */
    private static BatchStatus await(long execution) {
        long end = System.nanoTime() + 30_000_000_000L;
        while (true) {
            BatchStatus status = OPERATOR.getJobExecution(execution).getBatchStatus();
            switch (status) {
                case COMPLETED, FAILED, STOPPED, ABANDONED -> {
                    return status;
                }
                default -> {
                    if (System.nanoTime() > end) {
                        throw new IllegalStateException("execution " + execution + " still " + status + " after 30 s");
                    }
                    Thread.onSpinWait();
                }
            }
        }
    }

    /** The restart an application makes; a refusal by the documented exception is the correct answer. */
    private static Long restart(Round round, RunOutcomes outcomes) {
        try {
            long execution = OPERATOR.restart(round.failed(), fail(false));
            outcomes.recordSubmission(round.instance(), true);
            return execution;
        } catch (JobExecutionNotMostRecentException refused) {
            outcomes.recordSubmission(round.instance(), false);
            return null;
        }
    }

    private static void run(boolean serialized) throws Throwable {
        RunOutcomes outcomes = Pay.track();
        AtomicInteger bodies = new AtomicInteger();
        Map<Integer, Round> rounds = new ConcurrentHashMap<>();
        ReentrantLock restarting = new ReentrantLock();
        AsyncTestRunner.run(config(2, 20).build(), () -> {
            int body = bodies.getAndIncrement();
            Round round = rounds.computeIfAbsent(body / 2, ConcurrentRestartTest::newRound);
            AsyncTestContext.rendezvous(); // both workers hold the same failed execution
            Long execution;
            if (serialized) {
                restarting.lock();
                try {
                    execution = restart(round, outcomes);
                } finally {
                    restarting.unlock();
                }
            } else {
                execution = restart(round, outcomes);
            }
            if (execution != null) {
                BatchStatus status = await(execution);
                if (status != BatchStatus.COMPLETED) {
                    throw new AssertionError("restarted execution " + execution + " ended " + status);
                }
            }
            AsyncTestContext.rendezvous(); // every accepted restart has run to its end
            if (body % 2 == 0) {
                outcomes.assertRunAtMostOnce();
            }
        });
    }

    @Test
    void twoConcurrentRestartsOfOneFailedExecutionAreBothAcceptedAndRunTheJobTwice() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("ran more than once")
                && causeChain(thrown).contains("(ran 2 times, 2 of 2 submissions accepted)"), causeChain(thrown));
    }

    @Test
    void restartsMadeOneAfterTheOtherRunTheJobOnceAndRefuseTheSecond() throws Throwable {
        run(true);
    }
}
