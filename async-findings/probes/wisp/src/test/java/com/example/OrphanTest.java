package com.example;

import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** One thread removes the finished job while the other schedules a new one under its name. No assertion. */
class OrphanTest {
    static final Scheduler scheduler = new Scheduler();
    static final AtomicInteger round = new AtomicInteger();
    static final AtomicInteger role = new AtomicInteger();
    static volatile String name;
    static final LongAdder lost = new LongAdder();
    static volatile boolean added;

    @BeforeEachInvocation
    void finishedJob() throws Exception {
        if (name != null && added && scheduler.findJob(name).isEmpty()) lost.increment();
        name = "job-" + round.incrementAndGet();
        added = false;
        role.set(0);
        scheduler.schedule(name, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
        scheduler.cancel(name).toCompletableFuture().get();
    }

    @AsyncTest(threads = 2, invocations = 2000, detectAll = true, timeoutMs = 120_000)
    void removeAndSchedule() {
        if (role.getAndIncrement() % 2 == 0) {
            try {
                scheduler.remove(name);
            } catch (IllegalArgumentException replaced) {
                // the other thread got there first
            }
        } else {
            scheduler.schedule(name, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
            added = true;
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT rounds=" + round + " scheduled jobs lost=" + lost);
        scheduler.gracefullyShutdown();
    }
}
