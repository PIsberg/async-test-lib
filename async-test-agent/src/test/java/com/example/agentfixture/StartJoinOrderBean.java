package com.example.agentfixture;

import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.IntStream;

/**
 * Two monitors nested both ways round by a thread and one it starts, or by two tasks it submits. In
 * the first group a start, a join, a result, a latch or a signal keeps the nestings apart. In the second
 * nothing does: they only happen not to overlap, because the body waits for a thread or a pool in a
 * way that orders nothing the agent sees, which keeps the fixture from deadlocking.
 */
public class StartJoinOrderBean {

    private final Object alpha = new Object();
    private final Object beta = new Object();

    private int work;

    private void forward() {
        synchronized (alpha) {
            synchronized (beta) {
                work++;
            }
        }
    }

    private void reverse() {
        synchronized (beta) {
            synchronized (alpha) {
                work++;
            }
        }
    }

    // --- kept apart ------------------------------------------------------------------------------

    /** The parent's nesting ends before the child starts. */
    public void nestsThenStarts() throws InterruptedException {
        forward();
        Thread child = new Thread(this::reverse);
        child.start();
        awaitEnd(child);
    }

    /** The child has ended before the parent nests. */
    public void joinsThenNests() throws InterruptedException {
        Thread child = new Thread(this::reverse);
        child.start();
        child.join();
        forward();
    }

    /** Two children in turn: the second starts after the first was joined. */
    public void childrenInTurn() throws InterruptedException {
        Thread first = new Thread(this::forward);
        first.start();
        first.join();
        Thread second = new Thread(this::reverse);
        second.start();
        second.join();
    }

    /** The parent nests again on both sides of every child, more often than one edge keeps guards. */
    public void aLoopOfChildren() throws InterruptedException {
        for (int i = 0; i < 12; i++) {
            forward();
            Thread child = new Thread(this::reverse);
            child.start();
            child.join();
        }
        forward();
    }

    /** Submitted after the nesting, and done before the next one. */
    public void submitsAndGets() throws InterruptedException, ExecutionException {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            forward();
            Future<?> task = pool.submit(this::reverse);
            task.get();
            forward();
        } finally {
            pool.shutdown();
        }
    }

    /** The pool had terminated, which only happens once its tasks have ended. */
    public void pollsUntilThePoolTerminated() throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        pool.execute(this::reverse);
        pool.shutdown();
        while (!pool.isTerminated()) {
            Thread.sleep(1);
        }
        forward();
    }

    /** The child was seen to have ended. */
    public void pollsUntilTheChildEnded() throws InterruptedException {
        Thread child = new Thread(this::reverse);
        child.start();
        while (child.isAlive()) {
            Thread.sleep(1);
        }
        forward();
    }

    /** The child waits for a latch the parent opens after its nesting. */
    public void aLatchBetween() throws InterruptedException {
        CountDownLatch nested = new CountDownLatch(1);
        Thread child = new Thread(() -> {
            await(nested);
            reverse();
        });
        child.start();
        forward();
        nested.countDown();
        child.join();
    }

    /** A join that gives up after a while, but did not. */
    public void aTimedJoin() throws InterruptedException {
        Thread child = new Thread(this::reverse);
        child.start();
        child.join(TimeUnit.SECONDS.toMillis(30));
        forward();
    }

    /** A get that gives up after a while, but did not. */
    public void aTimedGet() throws InterruptedException, ExecutionException, TimeoutException {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> task = pool.submit(this::reverse);
            task.get(30, TimeUnit.SECONDS);
            forward();
        } finally {
            pool.shutdown();
        }
    }

    private final Object gate = new Object();
    private final ReentrantLock gateLock = new ReentrantLock();
    private final Condition opened = gateLock.newCondition();
    private boolean open;

    private void nestsThenNotifies() {
        forward();
        synchronized (gate) {
            open = true;
            gate.notifyAll();
        }
    }

    private void waitsThenNests() {
        synchronized (gate) {
            waitUntilOpen();
        }
        reverse();
    }

    private void waitsAndNestsInside() {
        synchronized (gate) {
            waitUntilOpen();
            reverse();
        }
    }

    private void waitUntilOpen() {
        while (!open) {
            try {
                gate.wait();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private void nestsThenSignals() {
        forward();
        gateLock.lock();
        try {
            open = true;
            opened.signalAll();
        } finally {
            gateLock.unlock();
        }
    }

    private void awaitsThenNests() {
        gateLock.lock();
        try {
            while (!open) {
                opened.await();
            }
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        } finally {
            gateLock.unlock();
        }
        reverse();
    }

    /** The second thread waits on a monitor until the first has nested and notified. */
    public void aNotifyBetween() throws InterruptedException {
        waiterFirst(this::nestsThenNotifies, this::waitsThenNests);
    }

    /** The same two threads, where the second comes late, finds the gate open and never waits. */
    public void aNotifyNobodyWaitedFor() throws InterruptedException {
        waiterLast(this::nestsThenNotifies, this::waitsThenNests);
    }

    /** The second nests while it still holds the monitor it waited on. */
    public void aNotifyAndANestingInside() throws InterruptedException {
        waiterFirst(this::nestsThenNotifies, this::waitsAndNestsInside);
    }

    /** {@link #aNotifyBetween()} with a condition of a lock. */
    public void aSignalBetween() throws InterruptedException {
        waiterFirst(this::nestsThenSignals, this::awaitsThenNests);
    }

    /** {@link #aNotifyNobodyWaitedFor()} with a condition of a lock. */
    public void aSignalNobodyWaitedFor() throws InterruptedException {
        waiterLast(this::nestsThenSignals, this::awaitsThenNests);
    }

    /** The one that waited hands on to a thread it starts, which nests in its place. */
    public void aNotifyAndThenAStart() throws InterruptedException {
        waiterFirst(this::nestsThenNotifies, () -> {
            synchronized (gate) {
                waitUntilOpen();
            }
            startAndJoin(this::reverse);
        });
    }

    private static void waiterFirst(Runnable signals, Runnable waits) throws InterruptedException {
        Thread waiter = new Thread(waits);
        waiter.start();
        while (waiter.getState() != Thread.State.WAITING) {
            Thread.sleep(1);
        }
        Thread signaller = new Thread(signals);
        signaller.start();
        signaller.join();
        waiter.join();
    }

    private static void waiterLast(Runnable signals, Runnable waits) throws InterruptedException {
        Thread signaller = new Thread(signals);
        Thread waiter = new Thread(waits);
        signaller.start();
        awaitEnd(signaller);
        waiter.start();
        signaller.join();
        waiter.join();
    }

    private volatile Future<?> handed;

    /** A child waits for the task its parent submitted, and nests after it. */
    public void aResultGotByAnotherThread() throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            Thread child = new Thread(() -> {
                Future<?> task = handed;
                while (task == null) {
                    Thread.onSpinWait();
                    task = handed;
                }
                try {
                    task.get();
                } catch (InterruptedException | ExecutionException e) {
                    throw new IllegalStateException(e);
                }
                reverse();
            });
            child.start();
            handed = pool.submit(this::forward);
            child.join();
        } finally {
            pool.shutdown();
        }
    }

    /** Each stage follows the one before it, on a pool where every task may get a thread of its own. */
    public void chainedStages() {
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            CompletableFuture.runAsync(this::forward, pool)
                    .thenRunAsync(this::reverse, pool)
                    .thenComposeAsync(nothing -> CompletableFuture.runAsync(this::forward, pool), pool)
                    .handleAsync((nothing, failed) -> {
                        reverse();
                        return null;
                    }, pool)
                    .join();
            forward();
        } finally {
            pool.shutdown();
        }
    }

    /** A child registers a function on the future of a task its parent submitted. */
    public void aStageRegisteredByAnotherThread() throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Void> nested = CompletableFuture.runAsync(this::forward, pool);
            Thread child = new Thread(() -> nested.thenRunAsync(this::reverse, pool).join());
            child.start();
            child.join();
        } finally {
            pool.shutdown();
        }
    }

    /** A stage function nests one way while the thread that registered it waits under a lock every caller takes. */
    public void aStageUnderTheCallersLockForward() {
        joinAStageUnderTheLock(this::forward);
    }

    /** The other way round, as another caller would. */
    public void aStageUnderTheCallersLockReverse() {
        joinAStageUnderTheLock(this::reverse);
    }

    private void joinAStageUnderTheLock(Runnable nesting) {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            synchronized (this) {
                CompletableFuture.completedFuture(null).thenRunAsync(nesting, pool).join();
            }
        } finally {
            pool.shutdown();
        }
    }

    /**
     * As {@link #aStageUnderTheCallersLockForward}, with the function run inside a task the caller waits
     * for, by the task that completes the future it follows.
     */
    public void aStageInsideATaskUnderTheCallersLockForward() throws InterruptedException, ExecutionException {
        waitUnderTheLock(completing(this::forward));
    }

    /** The other way round, as another caller would. */
    public void aStageInsideATaskUnderTheCallersLockReverse() throws InterruptedException, ExecutionException {
        waitUnderTheLock(completing(this::reverse));
    }

    private static Runnable completing(Runnable nesting) {
        CompletableFuture<Object> source = new CompletableFuture<>();
        source.thenRun(nesting);
        return () -> source.complete(null);
    }

    /**
     * A task its submitter waits for under a lock waits in turn for a future, and its thread runs one of the
     * functions that follow that future once it is done, as any thread that waited may. The function was
     * registered without a lock and another thread may run it next time, so the lock does not guard it (#2289).
     */
    public void aStageATaskRunsWhileItWaits() throws InterruptedException, ExecutionException {
        CompletableFuture<Object> source = new CompletableFuture<>();
        AtomicReference<Thread> waiting = new AtomicReference<>();
        CyclicBarrier oneOnEachThread = new CyclicBarrier(2);
        Runnable function = () -> {
            meet(oneOnEachThread);
            if (Thread.currentThread() == waiting.get()) {
                forward();
            }
        };
        source.thenRun(function);
        source.thenRun(function);
        Thread completing = new Thread(() -> {
            while (source.getNumberOfDependents() < 3) { // the third is the task, waiting
                Thread.onSpinWait();
            }
            source.complete(null);
        });
        completing.start();
        waitUnderTheLock(() -> {
            waiting.set(Thread.currentThread());
            source.join();
        });
        awaitEnd(completing);
    }

    /** One parallel stream after another, each nesting one way, and the caller last. */
    public void oneParallelStreamAfterAnother() {
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        IntStream.range(0, 2).parallel().forEach(i -> {
            meet(bothRunning);
            forward();
        });
        IntStream.range(0, 2).parallel().forEach(i -> {
            meet(bothRunning);
            reverse();
        });
        forward();
    }

    /** One parallel stream, whose {@code sorted} takes in every element before it hands on the first. */
    public void eitherSideOfASort() {
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        IntStream.range(0, 2).parallel().map(i -> {
            meet(bothRunning);
            forward();
            return i;
        }).sorted().forEach(i -> reverse());
    }

    // --- not kept apart --------------------------------------------------------------------------

    /** Two children, neither waiting for the other. */
    public void siblings() throws InterruptedException {
        Thread first = new Thread(this::forward);
        Thread second = new Thread(this::reverse);
        first.start();
        awaitEnd(first);
        second.start();
        first.join();
        second.join();
    }

    /** The parent goes on while its child runs. */
    public void parentAndChild() throws InterruptedException {
        Thread child = new Thread(this::reverse);
        child.start();
        awaitEnd(child);
        forward();
        child.join();
    }

    /** Two tasks of one pool, on two of its threads. */
    public void twoTasks() throws InterruptedException {
        ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
        try {
            pool.execute(this::forward);
            while (pool.getCompletedTaskCount() < 1) {
                Thread.sleep(1);
            }
            pool.execute(this::reverse);
            while (pool.getCompletedTaskCount() < 2) {
                Thread.sleep(1);
            }
        } finally {
            pool.shutdown();
        }
    }

    /** {@link #siblings()} under one lock both take first. */
    public void siblingsUnderOneGate() throws InterruptedException {
        Thread first = new Thread(() -> {
            synchronized (this) {
                forward();
            }
        });
        Thread second = new Thread(() -> {
            synchronized (this) {
                reverse();
            }
        });
        first.start();
        awaitEnd(first);
        second.start();
        first.join();
        second.join();
    }

    /** A task nests one way while its submitter waits for it under a lock every caller takes. */
    public void aTaskUnderTheCallersLockForward() throws InterruptedException, ExecutionException {
        waitUnderTheLock(this::forward);
    }

    /** The other way round, as another caller would. */
    public void aTaskUnderTheCallersLockReverse() throws InterruptedException, ExecutionException {
        waitUnderTheLock(this::reverse);
    }

    private void waitUnderTheLock(Runnable nesting) throws InterruptedException, ExecutionException {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            synchronized (this) {
                pool.submit(nesting).get();
            }
        } finally {
            pool.shutdown();
        }
    }

    /** As {@link #aTaskUnderTheCallersLockForward}, with a thread started and joined. */
    public void aChildUnderTheCallersLockForward() throws InterruptedException {
        joinUnderTheLock(this::forward);
    }

    /** The other way round, as another caller would. */
    public void aChildUnderTheCallersLockReverse() throws InterruptedException {
        joinUnderTheLock(this::reverse);
    }

    private void joinUnderTheLock(Runnable nesting) throws InterruptedException {
        synchronized (this) {
            Thread child = new Thread(nesting);
            child.start();
            child.join();
        }
    }

    /** As {@link #aTaskUnderTheCallersLockForward}, with the nesting in a thread the task starts and joins. */
    public void aGrandchildUnderTheCallersLockForward() throws InterruptedException, ExecutionException {
        waitUnderTheLock(() -> startAndJoin(this::forward));
    }

    /** The other way round, as another caller would. */
    public void aGrandchildUnderTheCallersLockReverse() throws InterruptedException, ExecutionException {
        waitUnderTheLock(() -> startAndJoin(this::reverse));
    }

    private static void startAndJoin(Runnable nesting) {
        Thread child = new Thread(nesting);
        child.start();
        try {
            child.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Started under a lock that is given back before the child nests, so it guards nothing. */
    public void startedUnderALockLongGoneForward() throws InterruptedException {
        startUnderTheLock(this::forward);
    }

    /** The other way round, as another caller would. */
    public void startedUnderALockLongGoneReverse() throws InterruptedException {
        startUnderTheLock(this::reverse);
    }

    private void startUnderTheLock(Runnable nesting) throws InterruptedException {
        CountDownLatch released = new CountDownLatch(1);
        Thread child = new Thread(() -> {
            await(released);
            nesting.run();
        });
        synchronized (this) {
            child.start();
        }
        released.countDown();
        child.join();
    }

    /** A nesting on the thread of a timer of its own. */
    public void aTimerTaskForward() throws InterruptedException {
        onATimer(this::forward);
    }

    /** The other way round, on another timer. */
    public void aTimerTaskReverse() throws InterruptedException {
        onATimer(this::reverse);
    }

    private static void onATimer(Runnable nesting) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        Timer timer = new Timer(true);
        timer.schedule(new TimerTask() {
            @Override
            public void run() {
                nesting.run();
                done.countDown();
            }
        }, 0);
        done.await();
        timer.cancel();
    }

    /** {@link #siblings()} started under one hold of a lock, which keeps neither from the other. */
    public void siblingsOfOneHolder() throws InterruptedException {
        synchronized (this) {
            siblings();
        }
    }

    /** Two stage functions, which reach the pool inside the JDK. */
    public void twoStages() throws InterruptedException {
        ThreadPoolExecutor pool = (ThreadPoolExecutor) Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<Void> done = CompletableFuture.completedFuture(null);
            done.thenRunAsync(this::forward, pool);
            while (pool.getCompletedTaskCount() < 1) {
                Thread.sleep(1);
            }
            done.thenRunAsync(this::reverse, pool);
            while (pool.getCompletedTaskCount() < 2) {
                Thread.sleep(1);
            }
        } finally {
            pool.shutdown();
        }
    }

    /** Two children, the first of which notifies under a monitor the second never takes. */
    public void aNotifyTheOtherNeverHears() throws InterruptedException {
        waiterLast(this::nestsThenNotifies, this::reverse);
    }

    /** The first notifies before it nests, so what the second learns under the monitor says nothing of that. */
    public void aNotifyBeforeTheNesting() throws InterruptedException {
        waiterLast(() -> {
            synchronized (gate) {
                open = true;
                gate.notifyAll();
            }
            forward();
        }, this::waitsThenNests);
    }

    /** Two elements of a parallel stream, on two threads, which only a plain look at a flag keeps from deadlocking. */
    public void aParallelStream() {
        CyclicBarrier bothRunning = new CyclicBarrier(2);
        AtomicBoolean nested = new AtomicBoolean();
        IntStream.range(0, 2).parallel().forEach(i -> {
            meet(bothRunning);
            if (i == 0) {
                forward();
                nested.setOpaque(true);
            } else {
                while (!nested.getOpaque()) {
                    Thread.onSpinWait();
                }
                reverse();
            }
        });
    }

    private static void meet(CyclicBarrier barrier) {
        try {
            barrier.await(30, TimeUnit.SECONDS);
        } catch (InterruptedException | BrokenBarrierException | TimeoutException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Waits in a way the agent does not follow, unlike a join, {@code isAlive()} or {@code getState()}: a thread that ended has no group. */
    private static void awaitEnd(Thread child) throws InterruptedException {
        while (child.getThreadGroup() != null) {
            Thread.sleep(1);
        }
    }

    public int work() {
        return work;
    }
}
