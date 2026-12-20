package com.example.agentfixture;

import java.lang.ref.Cleaner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Pages freed by a {@code Cleaner} once they are dropped (#2233), with actions that block its thread
 * and actions that do not. It records nothing: the woven register and the calls the actions make are
 * the only feed.
 */
public final class NativePages {

    private NativePages() {
    }

    /** The bug: the action sleeps before it frees. */
    public static void freedAfterASleep() throws InterruptedException {
        CountDownLatch freed = new CountDownLatch(1);
        drop(() -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            freed.countDown();
        });
        collectUntil(freed);
    }

    /** The bug: the action takes a lock the dropping thread still holds. */
    public static void freedUnderALockInUse() throws InterruptedException {
        ReentrantLock table = new ReentrantLock();
        CountDownLatch freed = new CountDownLatch(1);
        table.lock();
        try {
            drop(() -> {
                table.lock();
                try {
                    freed.countDown();
                } finally {
                    table.unlock();
                }
            });
            for (int i = 0; i < 500 && !table.hasQueuedThreads(); i++) {
                System.gc();
                TimeUnit.MILLISECONDS.sleep(10);
            }
        } finally {
            table.unlock();
        }
        collectUntil(freed);
    }

    /** Correct: the action frees, under a lock nobody else wants. */
    public static void freedAtOnce() throws InterruptedException {
        ReentrantLock table = new ReentrantLock();
        CountDownLatch freed = new CountDownLatch(1);
        drop(() -> {
            table.lock();
            try {
                freed.countDown();
            } finally {
                table.unlock();
            }
        });
        collectUntil(freed);
    }

    /** Correct: the same sleep, on the thread that closes the page. */
    public static void closedByItsOwner() {
        Cleaner.create().register(new Object(), () -> {
            try {
                Thread.sleep(1);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }).clean();
    }

    private static void drop(Runnable free) {
        Cleaner.create().register(new Object(), free);
    }

    private static void collectUntil(CountDownLatch freed) throws InterruptedException {
        for (int i = 0; i < 500 && freed.getCount() > 0; i++) {
            System.gc();
            freed.await(20, TimeUnit.MILLISECONDS);
        }
        if (freed.getCount() > 0) {
            throw new IllegalStateException("the dropped page was never collected");
        }
    }
}
