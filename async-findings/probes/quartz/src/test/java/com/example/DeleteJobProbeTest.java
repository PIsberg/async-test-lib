package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.SchedulerException;
import org.quartz.TriggerBuilder;
import org.quartz.impl.StdSchedulerFactory;
import se.deversity.asynctest.AsyncTest;

/**
 * Upstream reproducer: deleteJob on a one-shot job whose trigger fires at the same moment must not throw.
 * Six threads schedule one-shot jobs (startNow) on a RAMJobStore scheduler and delete every third one
 * right away, as an application cancelling work it has just queued does.
 */
class DeleteJobProbeTest {
    static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();

    public static class CountingJob implements Job {
        @Override
        public void execute(JobExecutionContext ctx) {
            RUNS.computeIfAbsent(ctx.getJobDetail().getKey().getName(), k -> new AtomicInteger()).incrementAndGet();
        }
    }

    static Scheduler scheduler;
    static final AtomicInteger next = new AtomicInteger();
    static final Set<String> scheduled = ConcurrentHashMap.newKeySet();
    static final Set<String> deleted = ConcurrentHashMap.newKeySet();
    static final LongAdder deleteCalls = new LongAdder();
    static final LongAdder deleteThrew = new LongAdder();
    static final LongAdder otherThrew = new LongAdder();
    static volatile String first;

    @BeforeAll
    static void start() throws Exception {
        Properties p = new Properties();
        p.setProperty("org.quartz.scheduler.instanceName", "deletejobprobe");
        p.setProperty("org.quartz.threadPool.threadCount", "4");
        p.setProperty("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore");
        p.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");
        scheduler = new StdSchedulerFactory(p).getScheduler();
        scheduler.start();
    }

    @AsyncTest(threads = 6, invocations = 600, timeoutMs = 300_000, useVirtualThreads = false)
    void scheduleThenDeleteEveryThird() {
        int n = next.incrementAndGet();
        String id = "j" + n;
        try {
            scheduler.scheduleJob(JobBuilder.newJob(CountingJob.class).withIdentity(id).build(),
                    TriggerBuilder.newTrigger().withIdentity(id).startNow().build());
            scheduled.add(id);
        } catch (SchedulerException e) {
            otherThrew.increment();
            return;
        }
        if (n % 3 == 0) {
            deleteCalls.increment();
            try {
                if (scheduler.deleteJob(new JobKey(id))) {
                    deleted.add(id);
                }
            } catch (SchedulerException e) {
                deleteThrew.increment();
                if (first == null) first = e.getMessage();
            }
        }
    }

    @AfterAll
    static void verify() throws Exception {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline
                && scheduled.stream().anyMatch(id -> !deleted.contains(id) && !RUNS.containsKey(id))) {
            Thread.sleep(50);
        }
        scheduler.shutdown(true);
        long twice = scheduled.stream().filter(id -> RUNS.containsKey(id) && RUNS.get(id).get() > 1).count();
        long neverRan = scheduled.stream().filter(id -> !deleted.contains(id) && !RUNS.containsKey(id)).count();
        System.out.println("RESULT jobs=" + scheduled.size() + " deleteJob calls=" + deleteCalls.sum()
                + " threw=" + deleteThrew.sum() + " other errors=" + otherThrew.sum() + " ran twice=" + twice
                + " never ran=" + neverRan + " first=" + first);
        assertEquals("0 threw, 0 ran twice, 0 never ran",
                deleteThrew.sum() + " threw, " + twice + " ran twice, " + neverRan + " never ran");
    }
}
