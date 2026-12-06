package com.example;

import com.coreoz.wisp.Job;
import com.coreoz.wisp.JobStatus;
import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.SchedulerConfig;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** One thread cancels a job as soon as findJob shows it, while another is still inside schedule(). */
public final class CancelNew {
    public static void main(String[] args) throws Exception {
        int trials = Integer.getInteger("trials", 20_000);
        var scheduler = new Scheduler();
        var failures = new LongAdder();
        var example = new AtomicReference<String>("");
        var next = new AtomicReference<String>();
        var done = new SynchronousQueue<Boolean>();
        var canceller = new Thread(() -> {
            try {
                for (int n = 0; n < trials; n++) {
                    String name = "job-" + n;
                    while (scheduler.findJob(name).isEmpty()) Thread.onSpinWait();
                    try {
                        scheduler.cancel(name);
                    } catch (IllegalStateException e) {
                        failures.increment();
                        example.compareAndSet("", e.getMessage().replaceAll("\\s+", " "));
                    }
                    done.put(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        canceller.start();
        for (int n = 0; n < trials; n++) {
            scheduler.schedule("job-" + n, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
            done.take();
        }
        String text = example.get();
        System.out.println("RESULT trials=" + trials + ": cancel threw IllegalStateException=" + failures + " " + text.substring(0, Math.min(60, text.length()))
                + (text.contains("Please open an issue") ? " ... Please open an issue" : ""));
        System.exit(0);
    }
}
