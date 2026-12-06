package com.example.regressions.jberet;

import jakarta.batch.api.AbstractBatchlet;
import jakarta.batch.api.BatchProperty;
import jakarta.batch.runtime.context.JobContext;
import jakarta.inject.Inject;
import jakarta.inject.Named;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The one step of job {@code settle}: fails when the job parameter {@code fail} is {@code true},
 * otherwise counts a completed payment for its job instance.
 */
@Named("regressionPay")
public class Pay extends AbstractBatchlet {

    private static final Map<Long, AtomicInteger> COMPLETED = new ConcurrentHashMap<>();

    @Inject
    JobContext context;

    @Inject
    @BatchProperty(name = "fail")
    String fail;

    @Override
    public String process() {
        if (Boolean.parseBoolean(fail)) {
            throw new IllegalStateException("the first attempt fails");
        }
        COMPLETED.computeIfAbsent(context.getInstanceId(), k -> new AtomicInteger()).incrementAndGet();
        return "paid";
    }

    /** How many runs of the step completed for this job instance. */
    static int completions(long instance) {
        AtomicInteger n = COMPLETED.get(instance);
        return n == null ? 0 : n.get();
    }
}
