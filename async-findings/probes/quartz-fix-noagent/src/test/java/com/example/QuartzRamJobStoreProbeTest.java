package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.TriggerBuilder;
import org.quartz.impl.StdSchedulerFactory;
import se.deversity.asynctest.AsyncTest;

/**
 * Invariants for Quartz with the RAMJobStore: a one-shot job runs at most once; every job that was not
 * deleted runs exactly once; scheduleJob and deleteJob from many threads never throw.
 */
class QuartzRamJobStoreProbeTest {
    static final Map<String, AtomicInteger> RUNS = new ConcurrentHashMap<>();

    public static class CountingJob implements Job {
        @Override public void execute(JobExecutionContext ctx) {
            RUNS.computeIfAbsent(ctx.getJobDetail().getKey().getName(), k -> new AtomicInteger()).incrementAndGet();
        }
    }

    private Scheduler scheduler;
    private final Set<String> deleted = ConcurrentHashMap.newKeySet();
    private final Set<String> scheduledIds = ConcurrentHashMap.newKeySet();
    private final AtomicInteger next = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() throws Exception {
        RUNS.clear();
        Properties p = new Properties();
        p.setProperty("org.quartz.scheduler.instanceName", "probe" + System.nanoTime());
        p.setProperty("org.quartz.threadPool.threadCount", "4");
        p.setProperty("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore");
        p.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");
        scheduler = new StdSchedulerFactory(p).getScheduler();
        scheduler.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        long deadline = System.nanoTime() + 20_000_000_000L;
        while (System.nanoTime() < deadline) {
            long pending = scheduledIds.stream().filter(id -> !deleted.contains(id) && !RUNS.containsKey(id)).count();
            if (pending == 0) break;
            Thread.sleep(50);
        }
        scheduler.shutdown(true);
        int twice = 0;
        int missing = 0;
        for (String id : scheduledIds) {
            AtomicInteger n = RUNS.get(id);
            if (n != null && n.get() > 1) twice++;
            if (!deleted.contains(id) && n == null) missing++;
        }
        assertEquals(0, errors.get(), "scheduleJob/deleteJob calls that threw");
        assertEquals(0, twice, "one-shot jobs that ran more than once");
        assertEquals(0, missing, "jobs never deleted that never ran");
    }

    @AsyncTest(threads = 6, invocations = 200, detectAll = true, timeoutMs = 300_000)
    void scheduleAndMaybeDelete() {
        String id = "j" + next.incrementAndGet();
        try {
            scheduler.scheduleJob(JobBuilder.newJob(CountingJob.class).withIdentity(id).build(),
                    TriggerBuilder.newTrigger().withIdentity(id).startNow().build());
            scheduledIds.add(id);
            if (ThreadLocalRandom.current().nextInt(3) == 0 && scheduler.deleteJob(new JobKey(id))) {
                deleted.add(id);
            }
        } catch (Exception e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
