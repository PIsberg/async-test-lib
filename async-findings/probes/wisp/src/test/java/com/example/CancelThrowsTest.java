package com.example;

import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/** CancelNewTest with the exception let out, as an ordinary test would. Fails on 2.5.0. */
class CancelThrowsTest {
    static final Scheduler scheduler = new Scheduler();
    static final AtomicInteger round = new AtomicInteger();
    static final AtomicInteger role = new AtomicInteger();
    static volatile String name;
    static final LongAdder threw = new LongAdder();

    @BeforeEachInvocation
    void nextName() {
        name = "job-" + round.incrementAndGet();
        role.set(0);
    }

    @AsyncTest(threads = 2, invocations = 2000, detectAll = true, timeoutMs = 120_000)
    void scheduleAndCancel() {
        String mine = name;
        if (role.getAndIncrement() % 2 == 0) {
            scheduler.schedule(mine, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
        } else {
            while (scheduler.findJob(mine).isEmpty()) Thread.onSpinWait();
            scheduler.cancel(mine);
        }
    }

    @AfterAll
    static void report() {
        System.out.println("RESULT rounds=" + round + " cancel threw=" + threw);
        scheduler.gracefullyShutdown();
    }
}
