package com.example;

import jakarta.batch.api.AbstractBatchlet;
import jakarta.batch.runtime.context.JobContext;
import jakarta.inject.Inject;
import jakarta.inject.Named;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** The batchlet: fails when told to, otherwise records that this job instance was paid. */
@Named("com.example.Pay")
public class Pay extends AbstractBatchlet {
    /** Completed runs per job instance id. */
    public static final Map<Long, AtomicInteger> paid = new ConcurrentHashMap<>();
    public static final Map<Long, AtomicInteger> running = new ConcurrentHashMap<>();
    public static final AtomicInteger overlapping = new AtomicInteger();
    public static volatile boolean failing;

    @Inject
    JobContext context;

    @Override
    public String process() throws Exception {
        long instance = context.getInstanceId();
        if (failing) throw new IllegalStateException("first attempt fails");
        if (running.computeIfAbsent(instance, k -> new AtomicInteger()).incrementAndGet() > 1) overlapping.incrementAndGet();
        try {
            Thread.sleep(20);
            paid.computeIfAbsent(instance, k -> new AtomicInteger()).incrementAndGet();
        } finally {
            running.get(instance).decrementAndGet();
        }
        return "done";
    }
}
