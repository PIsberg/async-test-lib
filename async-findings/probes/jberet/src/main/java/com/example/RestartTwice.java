package com.example;

import jakarta.batch.operations.JobOperator;
import jakarta.batch.runtime.BatchRuntime;
import jakarta.batch.runtime.BatchStatus;
import jakarta.batch.runtime.JobExecution;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A job execution fails once. Two threads then restart that same execution. Counts how often the
 * batchlet ran to completion for the job instance. No async-test-lib, no agent.
 *
 * Arguments: "together" or "one-after-the-other" (control), then optionally "wait" for the control
 * to let the first restart finish before the second is made. With -Dprobe.postgres=true it starts an
 * embedded PostgreSQL on port 54399 (Windows binaries); put postgres/ before the classes on the
 * classpath so that its jberet.properties is read.
 */
public class RestartTwice {
    public static void main(String[] args) throws Exception {
        boolean together = args[0].equals("together"), waiting = args.length > 1;
        if (Boolean.getBoolean("probe.postgres")) io.zonky.test.db.postgres.embedded.EmbeddedPostgres.builder().setPort(54399).start();
        JobOperator operator = BatchRuntime.getJobOperator();
        int trials = 50, paidTwice = 0;
        Map<String, Integer> refusals = new ConcurrentHashMap<>();
        for (int trial = 0; trial < trials; trial++) {
            Pay.failing = true;
            long failed = operator.start("settle", new Properties());
            await(operator, failed);
            if (operator.getJobExecution(failed).getBatchStatus() != BatchStatus.FAILED) throw new IllegalStateException("did not fail");
            Pay.failing = false;
            long instance = operator.getJobInstance(failed).getInstanceId();
            CyclicBarrier barrier = new CyclicBarrier(2);
            Map<Long, Boolean> executions = new ConcurrentHashMap<>();
            Runnable restart = () -> {
                try {
                    if (together) barrier.await();
                    long id = operator.restart(failed, new Properties());
                    executions.put(id, true);
                    if (waiting) await(operator, id);
                } catch (Exception e) {
                    refusals.merge(e.getClass().getSimpleName(), 1, Integer::sum);
                }
            };
            Thread a = new Thread(restart), b = new Thread(restart);
            a.start();
            if (!together) a.join();
            b.start();
            a.join();
            b.join();
            for (long id : executions.keySet()) await(operator, id);
            if (Pay.paid.getOrDefault(instance, new AtomicInteger()).get() > 1) paidTwice++;
        }
        System.out.println("RESULT " + (Boolean.getBoolean("probe.postgres") ? "postgres " : "h2 ") + String.join(" ", args) + " failedExecutions=" + trials + " completedTwice=" + paidTwice
                + " overlappingRuns=" + Pay.overlapping + " refusals=" + refusals);
        System.exit(0);
    }

    static void await(JobOperator operator, long execution) throws InterruptedException {
        long end = System.nanoTime() + 30_000_000_000L;
        while (true) {
            JobExecution state = operator.getJobExecution(execution);
            BatchStatus status = state.getBatchStatus();
            if (status == BatchStatus.COMPLETED || status == BatchStatus.FAILED || status == BatchStatus.STOPPED || status == BatchStatus.ABANDONED) return;
            if (System.nanoTime() > end) throw new IllegalStateException("execution " + execution + " still " + status);
            Thread.sleep(2);
        }
    }
}
