package com.example;

import com.coreoz.wisp.Job;
import com.coreoz.wisp.JobStatus;
import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.SchedulerConfig;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * One thread removes a finished job by name while another schedules a new job under that name, both documented calls.
 * Afterwards the new job must still be findable. {@code -Dtrials=20000 -Dserial=true} is the control.
 */
public final class Orphan {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 20_000);
        boolean serial = Boolean.getBoolean("serial");
        var scheduler = new Scheduler();
        var pool = Executors.newFixedThreadPool(2);
        int orphaned = 0;
        String doubled = "";
        for (int n = 0; n < trials; n++) {
            String name = "job-" + n;
            scheduler.schedule(name, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
            scheduler.cancel(name).toCompletableFuture().get(5, TimeUnit.SECONDS);
            var start = new CyclicBarrier(2);
            Callable<Object> remove = () -> {
                if (!serial) start.await();
                try {
                    scheduler.remove(name);
                } catch (IllegalArgumentException alreadyReplaced) {
                    return null;
                }
                return null;
            };
            var ran = new AtomicInteger();
            var running = new AtomicInteger();
            var overlap = new AtomicBoolean();
            Runnable task = () -> {
                ran.incrementAndGet();
                if (running.incrementAndGet() > 1) overlap.set(true);
                try {
                    Thread.sleep(20);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                running.decrementAndGet();
            };
            Callable<Object> add = () -> {
                if (!serial) start.await();
                return scheduler.schedule(name, task, Schedules.afterInitialDelay(Schedules.fixedDelaySchedule(Duration.ofMillis(1)), Duration.ofMillis(200)));
            };
            if (serial) {
                pool.submit(remove).get();
                pool.submit(add).get();
            } else {
                for (var f : pool.invokeAll(java.util.List.of(remove, add))) f.get();
            }
            if (scheduler.findJob(name).isPresent()) {
                scheduler.cancel(name);
                continue;
            }
            orphaned++;
            if (orphaned > 1) continue;
            // the name looks free, so the application schedules it again
            boolean cancellable = true;
            try {
                scheduler.cancel(name);
            } catch (IllegalArgumentException unknown) {
                cancellable = false;
            }
            var runsBefore = new AtomicInteger();
            overlap.set(false);
            var twin = scheduler.schedule(name, task, Schedules.fixedDelaySchedule(Duration.ofMillis(1)));
            Thread.sleep(500);
            doubled = " first lost job: cancel by name worked=" + cancellable + ", a second job accepted under the name=" + (twin != null) + ", status of both runs overlapping=" + overlap.get();
            scheduler.cancel(name);
        }
        System.out.println("RESULT " + (serial ? "serial (control)" : "concurrent") + " trials=" + trials + ": scheduled jobs missing from the scheduler=" + orphaned + doubled);
        System.exit(0);
    }
}
