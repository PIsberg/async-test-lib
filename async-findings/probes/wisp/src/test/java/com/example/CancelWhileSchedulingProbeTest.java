package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * One thread schedules a new job; the other cancels it as soon as findJob() can see it. A job that can be found
 * should be cancellable: cancel() must not throw IllegalStateException ("Cannot find the job ... Please open an issue").
 */
class CancelWhileSchedulingProbeTest {
    static final Scheduler scheduler = new Scheduler();
    static final AtomicInteger round = new AtomicInteger();
    static final AtomicInteger role = new AtomicInteger();
    static volatile String name;
    static final LongAdder cancels = new LongAdder();
    static final LongAdder threw = new LongAdder();

    @BeforeEachInvocation
    void nextName() {
        name = "job-" + round.incrementAndGet();
        role.set(0);
    }

    @AsyncTest(threads = 2, invocations = 2000, timeoutMs = 300_000, useVirtualThreads = false)
    void scheduleAndCancel() {
        String mine = name;
        if (role.getAndIncrement() == 0) {
            scheduler.schedule(mine, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
        } else {
            while (scheduler.findJob(mine).isEmpty()) {
                Thread.onSpinWait();
            }
            cancels.increment();
            try {
                scheduler.cancel(mine);
            } catch (IllegalStateException e) {
                threw.increment();
            }
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT cancels=" + cancels.sum() + " threw IllegalStateException=" + threw.sum());
        scheduler.gracefullyShutdown();
        assertEquals(0, threw.sum(), "cancel() calls on a job findJob() returned that threw IllegalStateException");
    }
}
