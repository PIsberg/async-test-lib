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
 * One worker thread that expires quickly, and two jobs with short delays. Each job must keep running.
 * -Dkeepalive=1 (ms) -Dseconds=60
 */
public final class Stall {
    public static void main(String[] args) throws Exception {
        long keepAlive = Long.getLong("keepalive", 1L);
        var scheduler = new Scheduler(SchedulerConfig.builder().minThreads(0).maxThreads(1).threadsKeepAliveTime(Duration.ofMillis(keepAlive)).build());
        var a = new LongAdder();
        var b = new LongAdder();
        Job first = scheduler.schedule("a", a::increment, Schedules.fixedDelaySchedule(Duration.ofMillis(keepAlive)));
        Job second = scheduler.schedule("b", b::increment, Schedules.fixedDelaySchedule(Duration.ofMillis(keepAlive + 1)));
        long lastA = 0, lastB = 0;
        int stalls = 0;
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(Integer.getInteger("seconds", 60));
        while (System.nanoTime() < end) {
            Thread.sleep(2000);
            if (a.sum() == lastA || b.sum() == lastB) {
                stalls++;
                System.out.println("RESULT no run in 2 s: a=" + a + " (" + first.status() + ") b=" + b + " (" + second.status() + ") pool=" + scheduler.stats().getThreadPoolStats());
                if (stalls == 3) break;
            }
            lastA = a.sum();
            lastB = b.sum();
        }
        System.out.println("RESULT keepalive=" + keepAlive + " ms: runs a=" + a + " b=" + b + " 2 s periods without a run=" + stalls);
        System.exit(0);
    }
}
