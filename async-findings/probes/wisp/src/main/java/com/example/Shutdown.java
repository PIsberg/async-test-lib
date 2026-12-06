package com.example;

import com.coreoz.wisp.Job;
import com.coreoz.wisp.JobStatus;
import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.SchedulerConfig;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** A running job is cancelled, then the scheduler is shut down. Does the cancel promise ever complete? */
public final class Shutdown {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(true));
        System.out.println("RESULT " + run(false));
        System.exit(0);
    }

    public static String run(boolean shutdown) throws Exception {
        var scheduler = new Scheduler();
        var running = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        scheduler.schedule("report", () -> {
            running.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, Schedules.fixedDelaySchedule(Duration.ofMillis(5)));
        running.await();
        var cancelled = scheduler.cancel("report").toCompletableFuture();
        var stopper = new Thread(() -> {
            if (shutdown) scheduler.gracefullyShutdown();
        });
        stopper.start();
        Thread.sleep(200);
        var statusWhileRunning = scheduler.findJob("report").orElseThrow().status();
        release.countDown();
        stopper.join();
        String promise;
        try {
            cancelled.get(10, TimeUnit.SECONDS);
            promise = "completed";
        } catch (TimeoutException e) {
            promise = "still not completed after 10 s";
        }
        if (!shutdown) scheduler.gracefullyShutdown();
        return (shutdown ? "cancel then shutdown" : "cancel only (control)") + ": status while the job still ran=" + statusWhileRunning
                + " cancel promise " + promise;
    }
}
