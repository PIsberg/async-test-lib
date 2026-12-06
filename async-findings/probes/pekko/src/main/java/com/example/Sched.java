package com.example;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;
import org.apache.pekko.actor.ActorSystem;
import org.apache.pekko.actor.Cancellable;

/**
 * Cancellable.cancel() returns true only if the task was prevented from running. Schedules a task a few ms ahead and
 * cancels it from another thread at about the same time; counts tasks that ran although cancel() returned true,
 * and cancel() results that were false although the task did not run. {@code -Dtasks=20000 -Ddelay=20}
 */
public final class Sched {
    public static void main(String[] args) throws Exception {
        System.out.println("RESULT " + run(Integer.getInteger("tasks", 20000), Integer.getInteger("delay", 20)));
        System.exit(0);
    }

    public static String run(int tasks, int delayMs) throws Exception {
        var system = ActorSystem.create("probe");
        var pool = Executors.newFixedThreadPool(8);
        var ranAfterTrue = new LongAdder();
        var falseButNeverRan = new LongAdder();
        var cancelledTrue = new LongAdder();
        var ranCount = new LongAdder();
        var latch = new CountDownLatch(tasks);
        try {
            for (int i = 0; i < tasks; i++) {
                var ran = new AtomicBoolean();
                Cancellable c = system.scheduler().scheduleOnce(Duration.ofMillis(delayMs), () -> ran.set(true), system.dispatcher());
                int spin = (i % 7) * 150_000;
                pool.execute(() -> {
                    try {
                        Thread.sleep(delayMs - 1);
                        for (int s = 0; s < spin; s++) Thread.onSpinWait();
                        boolean cancelled = c.cancel();
                        Thread.sleep(150);
                        if (cancelled) {
                            cancelledTrue.increment();
                            if (ran.get()) ranAfterTrue.increment();
                        } else if (!ran.get()) falseButNeverRan.increment();
                        if (ran.get()) ranCount.increment();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        latch.countDown();
                    }
                });
            }
            latch.await(300, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            system.terminate();
        }
        return tasks + " tasks cancelled about " + delayMs + " ms after scheduling: cancel() true " + cancelledTrue + ", ran " + ranCount + ", ran although cancel() returned true " + ranAfterTrue
                + ", cancel() false but never ran " + falseButNeverRan;
    }
}
