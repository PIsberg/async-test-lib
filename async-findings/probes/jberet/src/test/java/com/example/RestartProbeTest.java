package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jakarta.batch.operations.JobOperator;
import jakarta.batch.runtime.BatchRuntime;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight threads restart the same failed job execution in each round. The batchlet must complete at
 * most once for each job instance.
 */
class RestartProbeTest {
    static final int ROUNDS = 50;
    static JobOperator operator;
    static final long[] failed = new long[ROUNDS], instances = new long[ROUNDS];
    static final AtomicInteger bodies = new AtomicInteger();
    static final Map<Long, Boolean> restarts = new ConcurrentHashMap<>();
    static final Map<String, AtomicInteger> refusals = new ConcurrentHashMap<>();

    @BeforeAll
    static void failEveryInstanceOnce() throws Exception {
        operator = BatchRuntime.getJobOperator();
        Pay.failing = true;
        for (int i = 0; i < ROUNDS; i++) {
            failed[i] = operator.start("settle", new Properties());
            RestartTwice.await(operator, failed[i]);
            instances[i] = operator.getJobInstance(failed[i]).getInstanceId();
        }
        Pay.failing = false;
    }

    @AsyncTest(threads = 8, invocations = ROUNDS, detectAll = true, timeoutMs = 120000)
    void restartTheSameExecution() {
        int round = bodies.getAndIncrement() / 8;
        try {
            restarts.put(operator.restart(failed[round], new Properties()), true);
        } catch (Exception e) {
            refusals.computeIfAbsent(e.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet();
        }
    }

    @AfterAll
    static void verify() throws Exception {
        for (long id : restarts.keySet()) RestartTwice.await(operator, id);
        long twice = 0, never = 0, most = 0;
        for (long instance : instances) {
            int runs = Pay.paid.getOrDefault(instance, new AtomicInteger()).get();
            if (runs > 1) twice++;
            if (runs == 0) never++;
            most = Math.max(most, runs);
        }
        String out = "PROBE jberet instances=" + ROUNDS + " restartsAccepted=" + restarts.size() + " completedTwiceOrMore=" + twice
                + " never=" + never + " mostRunsOfOne=" + most + " overlappingRuns=" + Pay.overlapping + " refusals=" + refusals;
        System.out.println(out);
        assertEquals(0, twice, out);
    }
}
