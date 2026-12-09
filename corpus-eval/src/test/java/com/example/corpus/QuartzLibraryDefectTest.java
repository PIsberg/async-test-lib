package com.example.corpus;

// caught-by #1882: EXCEPTION deleteJob throws

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.quartz.Job;
import org.quartz.JobBuilder;
import org.quartz.JobExecutionContext;
import org.quartz.JobKey;
import org.quartz.Scheduler;
import org.quartz.TriggerBuilder;
import org.quartz.impl.StdSchedulerFactory;

import java.util.Date;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

import static com.example.corpus.LibraryDefectRuns.causeChain;
import static com.example.corpus.LibraryDefectRuns.config;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Quartz 2.5.2 with the {@code RAMJobStore}: {@code deleteJob} throws "Unable to unschedule
 * trigger" when the job's one-shot trigger completes during the call, although the trigger is
 * already gone (async-findings report 20, #1882).
 *
 * <p>Found by the invariant: scheduling and deleting never throw. The race is between the caller
 * and Quartz's own firing thread, so the twin schedules the same jobs an hour ahead: no trigger
 * completes during a delete, and nothing throws.
 */
class QuartzLibraryDefectTest {

    /** Public with a public constructor, as Quartz instantiates it by reflection. */
    public static class NoOpJob implements Job {
        @Override
        public void execute(JobExecutionContext context) { /* completing is all that matters */ }
    }

    private static void run(boolean later) throws Throwable {
        Properties p = new Properties();
        p.setProperty("org.quartz.scheduler.instanceName", "corpus" + System.nanoTime());
        p.setProperty("org.quartz.threadPool.threadCount", "4");
        p.setProperty("org.quartz.jobStore.class", "org.quartz.simpl.RAMJobStore");
        p.setProperty("org.quartz.scheduler.skipUpdateCheck", "true");
        Scheduler scheduler = new StdSchedulerFactory(p).getScheduler();
        scheduler.start();
        AtomicInteger next = new AtomicInteger();
        try {
            LibraryDefectRuns.run(config(6, later ? 50 : 400).build(), () -> {
                String id = "j" + next.incrementAndGet();
                TriggerBuilder<?> trigger = TriggerBuilder.newTrigger().withIdentity(id);
                scheduler.scheduleJob(JobBuilder.newJob(NoOpJob.class).withIdentity(id).build(),
                        (later ? trigger.startAt(new Date(System.currentTimeMillis() + 3_600_000L))
                                : trigger.startNow()).build());
                scheduler.deleteJob(new JobKey(id)); // throws if the trigger completes meanwhile
            });
        } finally {
            scheduler.shutdown(true);
        }
    }

    @Test
    @Tag("async-finding-1882")
    void deleteJobThrowsWhenItsTriggerCompletesDuringTheCall() {
        Throwable thrown = assertThrows(Throwable.class, () -> run(false));
        assertTrue(causeChain(thrown).contains("Unable to unschedule trigger"), causeChain(thrown));
    }

    @Test
    void deletingJobsThatHaveNotFiredNeverThrows() throws Throwable {
        run(true);
    }
}
