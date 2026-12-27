package com.example.agentfixture;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Phaser;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Plain code whose threads, locks, pools, futures and tasks have a {@code hashCode} and an {@code equals} that throw, and that
 * never asks for either. Whoever does is in {@link #ASKED}, also when what it threw was caught.
 */
public class OwnHashBean {

    /** Where a hash was asked for: the nearest callers. */
    public static final Queue<String> ASKED = new ConcurrentLinkedQueue<>();

    private static int asked() {
        ASKED.add(StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::toString)
                .filter(frame -> !frame.contains("OwnHashBean")).limit(6).toList()).toString());
        throw new IllegalStateException("the program asks for no hash");
    }

    static final class Worker extends Thread {
        Worker(Runnable work) {
            super(work);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Workers implements ThreadFactory {
        @Override
        public Thread newThread(Runnable work) {
            return new Worker(work);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Meeting extends Phaser {
        Meeting(int parties) {
            super(parties);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Latch extends CountDownLatch {
        Latch(int count) {
            super(count);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Permits extends Semaphore {
        Permits(int permits) {
            super(permits);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Barrier extends CyclicBarrier {
        Barrier(int parties) {
            super(parties);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class OneLock extends ReentrantLock {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class TwoLocks extends ReentrantReadWriteLock {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    /** A lock of the program's own, as a client of a lock server has. */
    static final class RemoteLock implements Lock {
        private final Lock behind;

        RemoteLock(Lock behind) {
            this.behind = behind;
        }

        @Override
        public void lock() {
            behind.lock();
        }

        @Override
        public void lockInterruptibly() throws InterruptedException {
            behind.lockInterruptibly();
        }

        @Override
        public boolean tryLock() {
            return behind.tryLock();
        }

        @Override
        public boolean tryLock(long time, TimeUnit unit) throws InterruptedException {
            return behind.tryLock(time, unit);
        }

        @Override
        public void unlock() {
            behind.unlock();
        }

        @Override
        public Condition newCondition() {
            return behind.newCondition();
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class RemoteLocks implements ReadWriteLock {
        private final ReentrantReadWriteLock behind = new ReentrantReadWriteLock();
        private final Lock read = new RemoteLock(behind.readLock());
        private final Lock write = new RemoteLock(behind.writeLock());

        @Override
        public Lock readLock() {
            return read;
        }

        @Override
        public Lock writeLock() {
            return write;
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Context extends InheritableThreadLocal<String> {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Pool extends ThreadPoolExecutor {
        Pool() {
            super(2, 2, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), new Workers());
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Timed extends ScheduledThreadPoolExecutor {
        Timed() {
            super(1, new Workers());
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Job implements Runnable, Callable<Integer> {
        private int runs;

        @Override
        public void run() {
            runs++;
        }

        @Override
        public Integer call() {
            return ++runs;
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Work extends FutureTask<Integer> {
        Work(Callable<Integer> work) {
            super(work);
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Promise extends CompletableFuture<Object> {
        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    static final class Half extends RecursiveTask<Integer> {
        private static final long serialVersionUID = 1L;

        private final int size;

        Half(int size) {
            this.size = size;
        }

        @Override
        protected Integer compute() {
            if (size == 1) {
                return 1;
            }
            Half left = new Half(size / 2);
            left.fork();
            return new Half(size - size / 2).compute() + left.join();
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    /** Something that is guarded by its own monitor, and handed over. */
    static final class Box {
        private int value;

        synchronized void put(int next) {
            value = next;
            notifyAll();
        }

        synchronized int take() throws InterruptedException {
            while (value == 0) {
                wait(10_000);
            }
            return value;
        }

        @Override
        public int hashCode() {
            return asked();
        }

        @Override
        public boolean equals(Object other) {
            return asked() == 0;
        }
    }

    public void threads() throws InterruptedException {
        int[] done = new int[1];
        Thread worker = new Workers().newThread(() -> done[0]++);
        worker.setDaemon(true);
        worker.start();
        worker.join();
        check(done[0] == 1 && !worker.isAlive() && worker.getState() == Thread.State.TERMINATED);
        Thread waiting = new Worker(() -> {
            try {
                Thread.sleep(60_000);
            } catch (InterruptedException stopped) {
                done[0]++;
            }
        });
        waiting.start();
        waiting.interrupt();
        waiting.join();
        check(done[0] == 2);
    }

    public void meetings() throws Exception {
        Meeting meeting = new Meeting(2);
        Latch latch = new Latch(1);
        Barrier barrier = new Barrier(2);
        Permits permits = new Permits(1);
        int[] seen = new int[1];
        Thread other = new Worker(() -> {
            meeting.arriveAndAwaitAdvance();
            permits.acquireUninterruptibly();
            seen[0]++;
            permits.release();
            latch.countDown();
            try {
                barrier.await(10, TimeUnit.SECONDS);
                meeting.awaitAdvanceInterruptibly(meeting.arrive(), 10, TimeUnit.SECONDS);
            } catch (Exception failed) {
                throw new IllegalStateException(failed);
            }
        });
        other.start();
        meeting.arriveAndAwaitAdvance();
        check(latch.await(10, TimeUnit.SECONDS) && latch.getCount() == 0);
        permits.acquire();
        check(seen[0] == 1);
        permits.release();
        barrier.await(10, TimeUnit.SECONDS);
        meeting.arriveAndDeregister();
        other.join();
        check(meeting.getPhase() == 2);
        meeting.forceTermination();
    }

    public void locks() throws InterruptedException {
        for (ReadWriteLock both : List.of(new RemoteLocks(), new TwoLocks())) {
            both.readLock().lock();
            both.readLock().unlock();
            both.writeLock().lock();
            both.writeLock().unlock();
            check(both.writeLock().tryLock(10, TimeUnit.SECONDS));
            both.writeLock().unlock();
        }
        for (Lock lock : List.of(new OneLock(), new RemoteLock(new ReentrantLock()))) {
            lock.lock();
            lock.lock();
            lock.unlock();
            lock.unlock();
            check(lock.tryLock());
            lock.unlock();
        }
        OneLock lock = new OneLock();
        Condition changed = lock.newCondition();
        lock.lock();
        try {
            changed.signalAll();
            check(lock.isHeldByCurrentThread());
        } finally {
            lock.unlock();
        }
    }

    public void pools() throws Exception {
        Context context = new Context();
        context.set("the caller's");
        Pool pool = new Pool();
        Timed timed = new Timed();
        ForkJoinPool forks = new ForkJoinPool(2);
        try {
            Future<Integer> first = pool.submit((Callable<Integer>) new Job());
            pool.execute(new Job());
            check(first.get(10, TimeUnit.SECONDS) == 1 && first.isDone());
            for (Future<Integer> each : pool.invokeAll(List.of(new Job(), new Job()))) {
                check(each.get() == 1);
            }
            Work work = new Work(new Job());
            pool.execute(work);
            check(work.get(10, TimeUnit.SECONDS) == 1);
            timed.schedule((Runnable) new Job(), 1, TimeUnit.MILLISECONDS).get(10, TimeUnit.SECONDS);
            timed.scheduleAtFixedRate(new Job(), 0, 1, TimeUnit.MILLISECONDS).cancel(false);
            check(forks.invoke(new Half(4)) == 4);
        } finally {
            context.remove();
            for (ExecutorService each : List.of(pool, timed, forks)) {
                each.shutdown();
                check(each.awaitTermination(10, TimeUnit.SECONDS) && each.isTerminated());
            }
        }
    }

    public void handOffs() throws Exception {
        Promise promise = new Promise();
        CompletableFuture<Object> after = promise.thenApply(box -> box);
        ArrayBlockingQueue<Object> queue = new ArrayBlockingQueue<>(1);
        ConcurrentHashMap<String, Object> map = new ConcurrentHashMap<>();
        AtomicReference<Object> slot = new AtomicReference<>();
        Box box = new Box();
        Thread other = new Worker(() -> {
            box.put(1);
            slot.set(box);
            queue.add(box);
            map.put("box", box);
            promise.complete(box);
        });
        other.start();
        check(box.take() == 1);
        check(((Box) promise.get(10, TimeUnit.SECONDS)).take() == 1);
        check(((Box) after.join()).take() == 1);
        check(((Box) queue.take()).take() == 1);
        check(((Box) map.get("box")).take() == 1);
        check(((Box) slot.get()).take() == 1);
        other.join();
    }

    private static void check(boolean asExpected) {
        if (!asExpected) {
            throw new IllegalStateException("not what a plain JVM gives");
        }
    }

    /** A thread that equals every other one. */
    static final class Alike extends Thread {

        Alike(Runnable work) {
            super(work);
        }

        @Override
        public int hashCode() {
            return 1;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Alike;
        }
    }

    private int sharedByTwo;

    /** Two threads that equal each other, and a field that both raise. */
    public void alikeThreadsRace() throws InterruptedException {
        Thread one = new Alike(() -> sharedByTwo++);
        Thread two = new Alike(() -> sharedByTwo++);
        one.start();
        two.start();
        one.join();
        two.join();
    }
}
