package com.example.agentfixture;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dispatcher threads that take an interrupt as their stop signal, as MBassador's do (#1964).
 *
 * <p>Each loop is its own method, so a finding names which one stopped. {@link #ownTask} runs a
 * task that sets the thread's interrupt flag, and its loop ends on the next {@code take} with a
 * task still queued. {@link #shutDown} runs only quiet tasks and is stopped from outside, which is
 * what the loop's catch is for. {@link #clearing} runs the same flag-setting task but clears the
 * flag after each task unless it is stopping, the fix, and is then stopped from outside.
 */
public final class Dispatchers {

    private Dispatchers() {
    }

    /** Sets this thread's interrupt flag, as a task that restores one would. */
    static void interruptThisThread() {
        Thread.currentThread().interrupt();
    }

    /**
     * {@return how many of the two queued tasks ran} A task sets the flag; the dispatcher ends on
     * the next take without running the second.
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int ownTask() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        int[] ran = new int[1];
        tasks.add(Dispatchers::interruptThisThread);
        tasks.add(() -> ran[0]++);
        Thread dispatcher = new Thread(() -> stopsOnItsOwnTask(tasks), "dispatcher-own-task");
        dispatcher.setDaemon(true);
        dispatcher.start();
        dispatcher.join(10_000);
        return ran[0];
    }

    private static void stopsOnItsOwnTask(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return whether the dispatcher stopped} It runs one quiet task, then waits on an empty
     * queue until it is interrupted from here.
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static boolean shutDown() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        tasks.add(() -> { });
        Thread dispatcher = new Thread(() -> stopsWhenShutDown(tasks), "dispatcher-shut-down");
        dispatcher.setDaemon(true);
        dispatcher.start();
        while (!tasks.isEmpty()) {
            Thread.onSpinWait();
        }
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return !dispatcher.isAlive();
    }

    private static void stopsWhenShutDown(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * {@return how many of the two queued tasks ran before it was stopped} The first sets the flag
     * and the dispatcher clears it, so both run; it is then interrupted from here.
     *
     * @throws InterruptedException when the join is interrupted
     */
    public static int clearing() throws InterruptedException {
        BlockingQueue<Runnable> tasks = new LinkedBlockingQueue<>();
        AtomicInteger ran = new AtomicInteger();
        tasks.add(() -> {
            interruptThisThread();
            ran.incrementAndGet();
        });
        tasks.add(ran::incrementAndGet);
        Thread dispatcher = new Thread(() -> clearsAfterEachTask(tasks), "dispatcher-clearing");
        dispatcher.setDaemon(true);
        dispatcher.start();
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (ran.get() < 2 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        dispatcher.interrupt();
        dispatcher.join(10_000);
        return ran.get();
    }

    private static void clearsAfterEachTask(BlockingQueue<Runnable> tasks) {
        while (true) {
            try {
                tasks.take().run();
                Thread.interrupted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
