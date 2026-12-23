package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * Each round starts with a finished job. Seven threads remove it while one schedules a new job under the same name;
 * whichever runs first, the new job must still be known to the scheduler afterwards. Fails on 2.5.0.
 */
class OrphanProbeTest {
    static final Scheduler scheduler = new Scheduler();
    static final AtomicInteger round = new AtomicInteger();
    static final AtomicInteger role = new AtomicInteger();
    static final LongAdder lost = new LongAdder();
    static volatile String name;

    @BeforeEachInvocation
    void aFinishedJob() throws Exception {
        name = "job-" + round.incrementAndGet();
        role.set(0);
        scheduler.schedule(name, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
        scheduler.cancel(name).toCompletableFuture().get();
    }

    @AsyncTest(threads = 8, invocations = 30_000, timeoutMs = 600_000)
    void removeWhileScheduling() {
        if (role.getAndIncrement() % 8 != 0) {
            try {
                scheduler.remove(name);
            } catch (IllegalArgumentException newJobAlreadyThere) {
                // schedule() ran first: the job under the name is the new one and must not be removed
            }
        } else {
            scheduler.schedule(name, () -> { }, Schedules.fixedDelaySchedule(Duration.ofHours(1)));
        }
    }

    @AfterEachInvocation
    void theNewJobIsStillKnown() {
        if (scheduler.findJob(name).isEmpty()) lost.increment();
        else scheduler.cancel(name);
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + round + " new jobs unknown to the scheduler=" + lost);
        scheduler.gracefullyShutdown();
        assertEquals(0, lost.sum(), "rounds in which the newly scheduled job was removed by the concurrent remove()");
    }
}
