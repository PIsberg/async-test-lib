package com.example.agentfixture;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.ref.Cleaner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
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

    /** The bug: the action enters a {@code synchronized} block the dropping thread is inside (#2237). */
    public static void freedInsideAMonitorInUse() throws InterruptedException {
        Object table = new Object();
        AtomicReference<Thread> cleaner = new AtomicReference<>();
        CountDownLatch freed = new CountDownLatch(1);
        synchronized (table) {
            drop(() -> {
                cleaner.set(Thread.currentThread());
                synchronized (table) {
                    freed.countDown();
                }
            });
            for (int i = 0; i < 500 && !isBlockedOn(table, cleaner.get()); i++) {
                System.gc();
                TimeUnit.MILLISECONDS.sleep(10);
            }
        }
        collectUntil(freed);
    }

    /**
     * The bug: the action calls a {@code synchronized} method of an object the dropping thread is
     * inside (#2243). The method takes its monitor from an access flag, so nothing woven runs before
     * the wait.
     */
    public static void freedThroughASynchronizedMethodInUse() throws InterruptedException {
        Table table = new Table();
        AtomicReference<Thread> cleaner = new AtomicReference<>();
        CountDownLatch freed = new CountDownLatch(1);
        synchronized (table) {
            drop(() -> {
                cleaner.set(Thread.currentThread());
                table.free(freed);
            });
            for (int i = 0; i < 500 && !isBlockedOn(table, cleaner.get()); i++) {
                System.gc();
                TimeUnit.MILLISECONDS.sleep(10);
            }
        }
        collectUntil(freed);
    }

    /**
     * Correct: the action calls a {@code synchronized} method nobody else holds, while the dropping
     * thread enters and leaves a monitor of its own, so a release is looked at while the action runs.
     */
    public static void freedThroughAFreeSynchronizedMethod() throws InterruptedException {
        Table table = new Table();
        Object own = new Object();
        CountDownLatch freed = new CountDownLatch(1);
        drop(() -> table.free(freed));
        for (int i = 0; i < 500 && freed.getCount() > 0; i++) {
            synchronized (own) {
                System.gc();
            }
            freed.await(20, TimeUnit.MILLISECONDS);
        }
        collectUntil(freed);
    }

    /** A page table whose free takes its monitor by the method's flag. */
    static final class Table {
        synchronized void free(CountDownLatch freed) {
            freed.countDown();
        }
    }

    /** A thread also blocks on monitors of the JDK's, while a class loads, so this names the one. */
    private static boolean isBlockedOn(Object monitor, Thread thread) {
        ThreadInfo info = thread == null ? null : ManagementFactory.getThreadMXBean().getThreadInfo(thread.threadId());
        return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
    }

    /** Correct: the action frees, under a lock nobody else wants. */
    public static void freedAtOnce() throws InterruptedException {
        ReentrantLock table = new ReentrantLock();
        CountDownLatch freed = new CountDownLatch(1);
        drop(() -> {
            table.lock();
            try {
                synchronized (table) {
                    freed.countDown();
                }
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
