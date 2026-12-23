package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.coreoz.wisp.Scheduler;
import com.coreoz.wisp.schedule.Schedules;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AfterEachInvocation;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.BeforeEachInvocation;

/**
 * A job is running. One thread cancels it and keeps the returned promise; the other shuts the scheduler down. The job
 * then returns. The cancel promise should complete once the job has stopped, shutdown or not.
 */
class CancelAcrossShutdownProbeTest {
    static volatile Scheduler scheduler;
    static volatile CountDownLatch running;
    static volatile CountDownLatch release;
    static volatile CountDownLatch shuttingDown;
    static volatile CompletableFuture<?> promise;
    static final AtomicInteger role = new AtomicInteger();
    static final LongAdder rounds = new LongAdder();
    static final LongAdder neverCompleted = new LongAdder();

    @BeforeEachInvocation
    void runningJob() throws InterruptedException {
        scheduler = new Scheduler();
        running = new CountDownLatch(1);
        release = new CountDownLatch(1);
        shuttingDown = new CountDownLatch(1);
        CountDownLatch started = running;
        CountDownLatch go = release;
        scheduler.schedule("report", () -> {
            started.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, Schedules.fixedDelaySchedule(Duration.ofMillis(5)));
        running.await();
        role.set(0);
    }

    @AsyncTest(threads = 2, invocations = 10, timeoutMs = 300_000, useVirtualThreads = false)
    void cancelAndShutDown() throws InterruptedException {
        if (role.getAndIncrement() == 0) {
            promise = scheduler.cancel("report").toCompletableFuture();
            shuttingDown.await();
            Thread.sleep(50); // let the shutdown begin before the job returns
            release.countDown();
        } else {
            shuttingDown.countDown();
            scheduler.gracefullyShutdown(); // waits for the running job
        }
    }

    @AfterEachInvocation
    void promiseCompleted() throws Exception {
        rounds.increment();
        try {
            promise.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            neverCompleted.increment();
        }
    }

    @AfterAll
    static void verify() {
        System.out.println("RESULT rounds=" + rounds.sum() + " cancel promise not completed 2 s after the job returned=" + neverCompleted.sum());
        assertEquals(0, neverCompleted.sum(), "cancel promises left uncompleted by a shutdown");
    }
}
