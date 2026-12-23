package com.example.agentfixture;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Makes the calls whose mistake only shows long after they returned, recording nothing (#1828): a
 * lock taken and never released, a future dropped whose task then fails, a thread-local left set.
 *
 * <p>Each method first notes the line of the call below it, so a test compares a report with the
 * code rather than with a number that moves when the file is edited.
 */
public class CallSiteBean {

    /** The line of the latest call under test. */
    public static volatile int line;

    /** What a pooled task leaves behind. */
    private static final ThreadLocal<String> TENANT = new ThreadLocal<>();

    private static void next() {
        line = StackWalker.getInstance().walk(frames -> frames.skip(1).findFirst().orElseThrow()).getLineNumber() + 1;
    }

    /** {@return a lock the caller now holds and this class never releases} */
    public Lock lockAndForget() {
        ReentrantLock lock = new ReentrantLock();
        next();
        lock.lock();
        return lock;
    }

    /** {@return a lock taken with a timed {@code tryLock} and never released} */
    public Lock tryLockAndForget() throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        next();
        boolean taken = lock.tryLock(1, TimeUnit.SECONDS);
        if (!taken) {
            throw new IllegalStateException("nobody else holds it");
        }
        return lock;
    }

    /** {@return a lock taken through a method reference, which has no line, and never released} */
    public Lock lockThroughAReference() {
        ReentrantLock lock = new ReentrantLock();
        Runnable take = lock::lock;
        take.run();
        return lock;
    }

    /** Submits a failing task and drops its future. */
    public void dropSubmit(ExecutorService pool) {
        next();
        pool.submit(CallSiteBean::fail);
    }

    /** Schedules a failing task once and drops its future. */
    public void dropSchedule(ScheduledExecutorService pool) {
        next();
        pool.schedule(CallSiteBean::fail, 0, TimeUnit.MILLISECONDS);
    }

    /** {@return the future of a heartbeat that fails on its first beat} */
    public ScheduledFuture<?> heartbeat(ScheduledExecutorService pool) {
        next();
        return pool.scheduleAtFixedRate(CallSiteBean::fail, 0, 1, TimeUnit.MILLISECONDS);
    }

    /** Starts a failing root future on {@code pool} and drops it. */
    public void dropAsync(ExecutorService pool) {
        next();
        CompletableFuture.runAsync(CallSiteBean::fail, pool);
    }

    /** Two tasks set a tenant and a third reads what the second left. */
    public void leaveATenant(ExecutorService onOneThread) throws Exception {
        onOneThread.submit(() -> TENANT.set("first")).get();
        onOneThread.submit(CallSiteBean::enter).get();
        onOneThread.submit(() -> TENANT.get()).get();
    }

    private static void enter() {
        next();
        TENANT.set("second");
    }

    private static void fail() {
        throw new IllegalStateException("only the future holds this");
    }
}
