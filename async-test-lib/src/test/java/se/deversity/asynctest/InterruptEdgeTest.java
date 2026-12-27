package se.deversity.asynctest;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.jspecify.annotations.Nullable;
import se.deversity.asynctest.diagnostics.RaceConditionDetector;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RecursiveAction;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Whoever finds a thread interrupted comes after what the thread that interrupted it did before (JLS 17.4.4), whichever way
 * it was interrupted and whichever way that is found.
 */
@Timeout(60)
class InterruptEdgeTest {

    private static final class Box {
        int value;
    }

    private Box box = new Box();
    private RaceConditionDetector detector = new RaceConditionDetector();
    private final AtomicReference<@Nullable Throwable> failed = new AtomicReference<>();
    private CountDownLatch inTheTask = new CountDownLatch(1);
    private CountDownLatch found = new CountDownLatch(1);
    private final AtomicReference<@Nullable Thread> runs = new AtomicReference<>();

    @AfterEach
    void nothingFailed() {
        assertNull(failed.get(), () -> "a step failed: " + failed.get());
    }

    private void update() {
        detector.recordFieldRead(box, "shared");
        box.value++;
        detector.recordFieldWrite(box, "shared");
    }

    /** {@return whether the updates so far race} What comes after is judged by itself. */
    private boolean isReported() {
        boolean reported = detector.analyzeRaceConditions().toString().contains(".shared: ");
        box = new Box();
        detector = new RaceConditionDetector();
        return reported;
    }

    /** A step that may throw. */
    private interface Step {
        void run() throws Exception;
    }

    private void running(Step step) {
        try {
            step.run();
        } catch (Throwable thrown) { // NOPMD AvoidCatchingThrowable - asserted after the test
            failed.set(thrown);
        }
    }

    private Thread thread(Step step) {
        return new Thread(() -> running(step));
    }

    /** Waits to be interrupted, and finds that in a catch, as woven code does. */
    private void findInACatch() {
        inTheTask.countDown();
        try {
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            AgentThreadHooks.interruptCaught(e, null);
            update();
        }
        found.countDown();
    }

    private void findByClearingTheFlag() {
        inTheTask.countDown();
        boolean interrupted;
        do {
            interrupted = Thread.interrupted();
            AgentThreadHooks.interruptFlagCleared(interrupted);
        } while (!interrupted);
        update();
        found.countDown();
    }

    private void findByReadingTheFlag() {
        inTheTask.countDown();
        while (!AgentThreadHooks.threadIsInterrupted(Thread.currentThread())) {
            Thread.onSpinWait();
        }
        Thread.interrupted(); // for whoever uses the thread next, and heard by nobody
        update();
        found.countDown();
    }

    private void findByAReferenceToTheClearedFlag() {
        inTheTask.countDown();
        while (!AgentThreadHooks.interruptedThroughAMethodReference()) {
            Thread.onSpinWait();
        }
        update();
        found.countDown();
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(latch.await(30, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("a thread that finds itself interrupted comes after the one that interrupted it")
    void anInterruptOrders() throws InterruptedException {
        List<Step> ways = List.of(this::findInACatch, this::findByClearingTheFlag, this::findByReadingTheFlag,
                this::findByAReferenceToTheClearedFlag);
        for (Step finds : ways) {
            Thread interrupted = thread(finds);
            interrupted.start();
            await(inTheTask);
            Thread other = thread(() -> {
                update();
                AgentThreadHooks.threadInterrupt(interrupted);
            });
            other.start();
            other.join();
            interrupted.join();
            assertFalse(isReported(), "way " + ways.indexOf(finds));
        }
    }

    @Test
    @DisplayName("each thread of a group and its subgroups comes after the one that interrupted the group (#2301)")
    void anInterruptOfAGroupOrders() throws InterruptedException {
        ThreadGroup group = new ThreadGroup("interrupted");
        ThreadGroup inner = new ThreadGroup(group, "inner");
        CountDownLatch end = new CountDownLatch(1);
        for (int i = 0; i < 20; i++) { // more than the group says it has when it is asked first
            new Thread(inner, () -> running(() -> {
                while (end.getCount() > 0) {
                    try {
                        end.await();
                    } catch (InterruptedException expected) {
                        Thread.interrupted();
                    }
                }
            })).start();
        }
        Thread interrupted = new Thread(inner, () -> running(this::findInACatch));
        interrupted.start();
        await(inTheTask);
        Thread other = thread(() -> {
            update();
            AgentThreadHooks.threadGroupInterrupt(group);
        });
        other.start();
        other.join();
        interrupted.join();
        end.countDown();
        assertFalse(isReported());
    }

    @Test
    @DisplayName("what a thread's own interrupt() does before its super call comes before whoever finds it interrupted (#2301)")
    void anInterruptOfItsOwnOrders() throws InterruptedException {
        for (boolean told : List.of(true, false)) {
            inTheTask = new CountDownLatch(1);
            Thread interrupted = new Thread(() -> running(this::findInACatch)) {
                @Override
                public void interrupt() {
                    update();
                    if (told) {
                        AgentFutureTaskHooks.superThreadInterrupt(this);
                    }
                    super.interrupt();
                }
            };
            interrupted.start();
            await(inTheTask);
            Thread other = thread(() -> AgentThreadHooks.threadInterrupt(interrupted));
            other.start();
            other.join();
            interrupted.join();
            assertEquals(!told, isReported());
        }
    }

    @Test
    @DisplayName("a method reference to interrupt orders as the call does")
    void aMethodReferenceOrders() throws InterruptedException {
        for (boolean bound : List.of(true, false)) {
            Thread interrupted = thread(this::findInACatch);
            interrupted.start();
            Thread other = thread(() -> {
                update();
                if (bound) {
                    AgentThreadHooks.interruptThroughAMethodReference(interrupted, "here");
                } else {
                    AgentThreadHooks.interruptThroughAnUnboundReference("here", interrupted);
                }
            });
            other.start();
            other.join();
            interrupted.join();
            assertFalse(isReported(), "bound: " + bound);
        }
    }

    @Test
    @DisplayName("whoever finds another thread interrupted comes after the one that did so, itself included")
    void anotherThreadsFlagOrders() throws InterruptedException {
        for (boolean itself : List.of(true, false)) {
            CountDownLatch end = new CountDownLatch(1);
            Thread interrupted = thread(() -> {
                if (itself) {
                    update();
                    AgentThreadHooks.threadInterrupt(Thread.currentThread());
                }
                boolean ended = false;
                while (!ended) { // whatever its flag says
                    ended = end.getCount() == 0;
                    Thread.onSpinWait();
                }
            });
            interrupted.start();
            Thread other = thread(() -> {
                if (!itself) {
                    update();
                    AgentThreadHooks.threadInterrupt(interrupted);
                }
            });
            other.start();
            Thread reader = thread(() -> {
                while (!AgentThreadHooks.threadIsInterrupted(interrupted)) {
                    Thread.onSpinWait();
                }
                update();
            });
            reader.start();
            reader.join();
            end.countDown();
            interrupted.join();
            assertFalse(isReported(), "itself: " + itself);
        }
    }

    @Test
    @DisplayName("a flag that is not set, another thread's interrupt and what is done after one order nobody")
    void whatDoesNotInterruptOrdersNobody() throws InterruptedException {
        Thread interrupted = thread(this::findInACatch);
        interrupted.start();
        await(inTheTask);
        CountDownLatch end = new CountDownLatch(1);
        Thread another = new Thread(() -> running(() -> await(end)));
        another.start();
        Thread first = thread(() -> {
            update();
            assertFalse(AgentThreadHooks.threadIsInterrupted(another));
        });
        first.start();
        first.join();
        Thread second = thread(() -> {
            AgentThreadHooks.interruptFlagCleared(Thread.interrupted());
            assertFalse(AgentThreadHooks.threadIsInterrupted(another));
            AgentThreadHooks.threadInterrupt(interrupted); // which the first had nothing to do with
        });
        second.start();
        second.join();
        interrupted.join();
        end.countDown();
        another.join();
        assertTrue(isReported(), "the thread that was interrupted comes after the second alone");
    }

    @Test
    @DisplayName("an update after the interrupt is ordered before nobody")
    void anUpdateAfterTheInterruptIsNot() throws InterruptedException {
        Thread interrupted = thread(this::findInACatch);
        interrupted.start();
        await(inTheTask);
        AgentThreadHooks.threadInterrupt(interrupted);
        await(found);
        update();
        interrupted.join();
        assertTrue(isReported());
    }

    /** Has a task of {@code pool} wait to be interrupted, by the thread that then updates and does {@code interrupts}. */
    private boolean isReportedWhen(ExecutorService pool, Callable<Future<?>> submit, Interrupting interrupts) throws Exception {
        inTheTask = new CountDownLatch(1);
        found = new CountDownLatch(1);
        runs.set(null);
        try {
            Future<?> future = submit.call();
            await(inTheTask);
            Thread other = thread(() -> {
                update();
                interrupts.interrupt(future);
            });
            other.start();
            other.join();
            await(found);
            return isReported();
        } finally {
            pool.shutdownNow();
        }
    }

    /** What interrupts the thread of a task. */
    private interface Interrupting {
        void interrupt(Future<?> future) throws Exception;
    }

    private static ThreadPoolExecutor one() {
        return new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
    }

    @Test
    @DisplayName("a task that a cancel interrupts comes after the thread that cancelled it")
    void aCancelOrders() throws Exception {
        ThreadPoolExecutor pool = one();
        assertFalse(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) this::findInACatch),
                future -> AgentConcurrencyUtilHooks.cancel(future, true)));
    }

    @Test
    @DisplayName("a run of a periodic task that a cancel interrupts comes after the thread that cancelled it")
    void aCancelOfAPeriodicTaskOrders() throws Exception {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
        assertFalse(isReportedWhen(pool,
                () -> AgentConcurrencyUtilHooks.scheduleAtFixedRate(pool, this::findInACatch, 0, 1, TimeUnit.DAYS),
                future -> AgentConcurrencyUtilHooks.cancel(future, true)));
    }

    @Test
    @DisplayName("a FutureTask of the program's own that a cancel interrupts comes after the thread that cancelled it")
    void aCancelOfAnOwnTaskOrders() throws Exception {
        ThreadPoolExecutor pool = one();
        FutureTask<Object> own = new FutureTask<>(this::findInACatch, "v");
        assertFalse(isReportedWhen(pool, () -> {
            AgentConcurrencyUtilHooks.submit(pool, own);
            return own;
        }, future -> AgentConcurrencyUtilHooks.cancel(future, true)));
    }

    @Test
    @DisplayName("a FutureTask with a thread of its own that a cancel interrupts comes after the thread that cancelled it")
    void aCancelOfATaskWithItsOwnThreadOrders() throws Exception {
        ThreadPoolExecutor unused = one();
        FutureTask<Object> own = new FutureTask<>(this::findInACatch, "v");
        assertFalse(isReportedWhen(unused, () -> {
            AgentThreadHooks.threadTarget(own);
            Thread thread = new Thread(own);
            AgentThreadHooks.threadConstructed(thread);
            thread.start();
            return own;
        }, future -> AgentConcurrencyUtilHooks.cancel(future, true)));
    }

    @Test
    @DisplayName("a cancel that interrupts nobody orders nobody who is interrupted by another")
    void aCancelWithoutAnInterruptOrdersNobody() throws Exception {
        ThreadPoolExecutor pool = one();
        AtomicReference<@Nullable Thread> runs = new AtomicReference<>();
        assertTrue(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> {
            runs.set(Thread.currentThread());
            findInACatch();
        }), future -> {
            AgentConcurrencyUtilHooks.cancel(future, false);
            Thread interrupted = runs.get();
            assertTrue(interrupted != null);
            Thread third = thread(() -> AgentThreadHooks.threadInterrupt(interrupted));
            third.start();
            third.join();
        }));
    }

    /** Runs {@code task} by {@code handOver}, cancels it by {@code cancel}, and then interrupts it from a third thread. */
    private boolean isReportedWhenAnotherInterrupts(ExecutorService pool, Callable<Future<?>> handOver, Interrupting cancel)
            throws Exception {
        return isReportedWhen(pool, handOver, future -> {
            cancel.interrupt(future);
            Thread interrupted = runs.get();
            assertTrue(interrupted != null);
            Thread third = thread(() -> AgentThreadHooks.threadInterrupt(interrupted));
            third.start();
            third.join();
        });
    }

    private void isRunAndInterrupted() {
        runs.set(Thread.currentThread());
        findInACatch();
    }

    @Test
    @DisplayName("a cancel that comes too late orders nobody who is interrupted by another")
    void aCancelThatComesTooLateOrdersNobody() throws Exception {
        FutureTask<Object> done = new FutureTask<>(() -> "v") {
            @Override
            protected void done() {
                isRunAndInterrupted();
            }
        };
        FutureTask<Object> saysNo = new FutureTask<>(this::isRunAndInterrupted, "v") {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                return false;
            }
        };
        for (FutureTask<Object> own : List.of(done, saysNo)) {
            ThreadPoolExecutor pool = one();
            assertTrue(isReportedWhenAnotherInterrupts(pool, () -> {
                AgentConcurrencyUtilHooks.submit(pool, own);
                return own;
            }, future -> assertFalse(AgentConcurrencyUtilHooks.cancel(future, true))), own == done ? "done" : "says no");
        }
    }

    @Test
    @DisplayName("a cancel that the task answers with a no orders the thread it interrupts, and whoever finds the task cancelled")
    void aCancelThatIsDeniedOrders() throws Exception {
        for (boolean interrupted : List.of(true, false)) {
            FutureTask<Object> denies = new FutureTask<>(this::findInACatch, "v") {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    super.cancel(mayInterruptIfRunning);
                    return false;
                }
            };
            ThreadPoolExecutor pool = one();
            assertFalse(isReportedWhen(pool, () -> {
                if (interrupted) {
                    AgentConcurrencyUtilHooks.submit(pool, denies);
                } else {
                    AgentConcurrencyUtilHooks.submit(pool, () -> {
                        inTheTask.countDown();
                        while (!AgentConcurrencyUtilHooks.isCancelled(denies)) {
                            Thread.onSpinWait();
                        }
                        update();
                        found.countDown();
                    });
                }
                return denies;
            }, future -> assertFalse(AgentConcurrencyUtilHooks.cancel(future, true))), "interrupted: " + interrupted);
        }
    }

    @Test
    @DisplayName("and so does one of a pool with a close of its own, whose super call does the stopping (#2294)")
    void aCloseOfItsOwnByAnInterruptedThreadOrders() throws Exception {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(OwnClose.class.getName());
        AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
        try {
            OwnClose pool = new OwnClose();
            assertFalse(isReportedWhen(pool, () -> {
                AgentConcurrencyUtilHooks.execute(pool, this::findInACatch);
                return CompletableFuture.completedFuture(null);
            }, future -> {
                Thread.currentThread().interrupt();
                AgentConcurrencyUtilHooks.closeExecutor(pool);
                assertTrue(Thread.interrupted());
            }));
        } finally {
            AsyncTestContext.uninstall();
        }
    }

    /** A pool with a {@code close} of its own, whose super call the agent has rewritten (#2294). */
    private static final class OwnClose extends ThreadPoolExecutor {
        OwnClose() {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        }

        @Override
        public void close() {
            try {
                AgentConcurrencyUtilHooks.superClose(this, MethodHandles.lookup().findSpecial(ThreadPoolExecutor.class, "close",
                        MethodType.methodType(void.class), OwnClose.class));
            } catch (Throwable e) {
                throw new AssertionError(e);
            }
        }
    }

    @Test
    @DisplayName("a close by a thread that is interrupted stops the pool, and orders the tasks it interrupts")
    void aCloseByAnInterruptedThreadOrders() throws Exception {
        List<ExecutorService> pools = List.of(one(), new ForkJoinPool(1), Executors.newVirtualThreadPerTaskExecutor());
        for (ExecutorService pool : pools) {
            assertFalse(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) this::findInACatch), future -> {
                Thread.currentThread().interrupt();
                AgentConcurrencyUtilHooks.closeExecutor(pool);
                assertTrue(Thread.interrupted());
            }), pool.getClass().getSimpleName());
        }
    }

    @Test
    @DisplayName("a close by an interrupted thread that has stopped the pool before interrupts nobody once more")
    void aCloseOfAStoppedPoolOrdersNobody() throws Exception {
        ThreadPoolExecutor pool = one();
        AtomicReference<Thread> closer = new AtomicReference<>();
        assertTrue(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, () -> {
            inTheTask.countDown();
            Thread closing = closer.get();
            while (closing == null || closing.getState() != Thread.State.TIMED_WAITING) {
                Thread.onSpinWait();
                closing = closer.get();
            }
            findInACatch(); // the interrupt of the stop, which it has yet to look for
        }), future -> {
            AgentConcurrencyUtilHooks.shutdownNow(pool);
            update();
            closer.set(Thread.currentThread());
            Thread.currentThread().interrupt();
            AgentConcurrencyUtilHooks.closeExecutor(pool);
            assertTrue(Thread.interrupted());
        }));
    }

    @Test
    @DisplayName("a close that waits for the tasks orders none of them that somebody else interrupts")
    void aCloseThatWaitsOrdersNobody() throws Exception {
        ThreadPoolExecutor pool = one();
        assertTrue(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) this::isRunAndInterrupted), future -> {
            Thread interrupted = runs.get();
            assertTrue(interrupted != null);
            Thread third = thread(() -> {
                while (!pool.isShutdown()) {
                    Thread.onSpinWait();
                }
                AgentThreadHooks.threadInterrupt(interrupted);
            });
            third.start();
            AgentConcurrencyUtilHooks.closeExecutor(pool);
            third.join();
        }));
    }

    @Test
    @DisplayName("a cancel of a fork/join task interrupts nobody, unless the pool made it of a function and the JDK does so")
    void aCancelOfAForkJoinTaskOrdersWhomItInterrupts() throws Exception {
        RecursiveAction forked = new RecursiveAction() {
            @Override
            protected void compute() {
                AgentForkJoinHooks.computeStarting(this);
                try {
                    isRunAndInterrupted();
                } finally {
                    AgentForkJoinHooks.computeEnded();
                }
            }
        };
        ForkJoinPool pool = new ForkJoinPool(1);
        assertTrue(isReportedWhenAnotherInterrupts(pool, () -> {
            AgentForkJoinHooks.poolExecute(pool, forked);
            return forked;
        }, future -> assertTrue(AgentConcurrencyUtilHooks.cancel(future, true))));
        ForkJoinPool other = new ForkJoinPool(1);
        boolean interrupts = Runtime.version().feature() >= 22;
        assertEquals(!interrupts, isReportedWhenAnotherInterrupts(other,
                () -> AgentConcurrencyUtilHooks.submit(other, (Runnable) this::isRunAndInterrupted),
                future -> assertTrue(AgentConcurrencyUtilHooks.cancel(future, true))));
    }

    @Test
    @DisplayName("whoever asks a thread that has cleared its flag comes after nobody who interrupted it before")
    void aFlagThatWasClearedOrdersNobody() throws InterruptedException {
        CountDownLatch end = new CountDownLatch(1);
        Thread interrupted = thread(() -> {
            inTheTask.countDown();
            while (!Thread.interrupted()) {
                Thread.onSpinWait();
            }
            found.countDown();
            await(end);
        });
        interrupted.start();
        Thread interrupting = thread(() -> {
            await(inTheTask);
            update();
            AgentThreadHooks.threadInterrupt(interrupted);
        });
        interrupting.start();
        await(found);
        interrupting.join();
        Thread asking = thread(() -> {
            assertFalse(AgentThreadHooks.threadIsInterrupted(interrupted));
            update();
        });
        asking.start();
        asking.join();
        end.countDown();
        interrupted.join();
        assertTrue(isReported());
    }

    @Test
    @DisplayName("a cancel of a CompletableFuture interrupts nobody")
    void aCancelOfACompletableFutureOrdersNobody() throws Exception {
        ThreadPoolExecutor pool = one();
        AtomicReference<@Nullable Thread> runs = new AtomicReference<>();
        assertTrue(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.runAsync(() -> {
            runs.set(Thread.currentThread());
            findInACatch();
        }, pool), future -> {
            assertTrue(future instanceof CompletableFuture<?>);
            AgentConcurrencyUtilHooks.cancel(future, true);
            Thread interrupted = runs.get();
            assertTrue(interrupted != null);
            Thread third = thread(() -> AgentThreadHooks.threadInterrupt(interrupted));
            third.start();
            third.join();
        }));
    }

    @Test
    @DisplayName("a task that shutdownNow interrupts comes after the thread that called it, also when the pool was shut down before")
    void aShutdownNowOrders() throws Exception {
        ThreadPoolExecutor pool = one();
        assertFalse(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) this::findInACatch),
                future -> AgentConcurrencyUtilHooks.shutdownNow(pool)));
    }

    /** A pool whose first {@code shutdownNow} stops nothing. */
    private static final class Unstoppable extends ThreadPoolExecutor {
        private final boolean says;
        private final AtomicBoolean called = new AtomicBoolean();

        Unstoppable(boolean says) {
            super(1, 1, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
            this.says = says;
        }

        @Override
        public List<Runnable> shutdownNow() {
            if (called.getAndSet(true)) {
                return super.shutdownNow(); // the test's own, once it is over
            }
            if (says) {
                throw new UnsupportedOperationException();
            }
            return List.of();
        }
    }

    @Test
    @DisplayName("a shutdownNow of the program's own that does nothing orders nobody who is interrupted by another")
    void aShutdownNowThatDoesNothingOrdersNobody() throws Exception {
        AgentConcurrencyUtilHooks.poolSuperCallsWoven(Unstoppable.class.getName());
        for (boolean says : List.of(false, true)) {
            Unstoppable pool = new Unstoppable(says);
            assertTrue(isReportedWhenAnotherInterrupts(pool, () -> {
                AsyncTestContext.install(new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build()));
                try {
                    AgentConcurrencyUtilHooks.execute(pool, this::isRunAndInterrupted); // wrapped, so that it knows its pool
                } finally {
                    AsyncTestContext.uninstall();
                }
                return new CompletableFuture<>();
            }, future -> {
                if (says) {
                    assertThrows(UnsupportedOperationException.class, () -> AgentConcurrencyUtilHooks.shutdownNow(pool));
                } else {
                    AgentConcurrencyUtilHooks.shutdownNow(pool);
                }
            }), "it says so: " + says);
        }
    }

    @Test
    @DisplayName("a second shutdown that interrupts orders the task it interrupts, though it orders nobody else")
    void aShutdownNowAfterAShutdownOrders() throws Exception {
        ThreadPoolExecutor pool = one();
        assertFalse(isReportedWhen(pool, () -> {
            Future<?> future = AgentConcurrencyUtilHooks.submit(pool, (Runnable) this::findInACatch);
            Thread third = thread(() -> AgentConcurrencyUtilHooks.shutdown(pool));
            third.start();
            third.join();
            return future;
        }, future -> AgentConcurrencyUtilHooks.shutdownNow(pool)));
    }

    @Test
    @DisplayName("a run of a periodic task that shutdownNow interrupts comes after the thread that called it")
    void aShutdownNowOrdersAPeriodicTask() throws Exception {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
        assertFalse(isReportedWhen(pool,
                () -> AgentConcurrencyUtilHooks.scheduleWithFixedDelay(pool, this::findInACatch, 0, 1, TimeUnit.DAYS),
                future -> AgentConcurrencyUtilHooks.shutdownNow(pool)));
    }

    @Test
    @DisplayName("a fork/join task that shutdownNow interrupts comes after the thread that called it")
    void aShutdownNowOrdersAForkJoinTask() throws Exception {
        ForkJoinPool pool = new ForkJoinPool(1);
        RecursiveAction task = new RecursiveAction() {
            @Override
            protected void compute() {
                AgentForkJoinHooks.computeStarting(this);
                try {
                    findInACatch();
                } finally {
                    AgentForkJoinHooks.computeEnded();
                }
            }
        };
        assertFalse(isReportedWhen(pool, () -> {
            AgentForkJoinHooks.poolExecute(pool, task);
            return task;
        }, future -> AgentConcurrencyUtilHooks.shutdownNow(pool)));
    }

    @Test
    @DisplayName("a shutdown that interrupts no task orders none that is interrupted by another")
    void aShutdownOrdersNobodyWhoIsInterrupted() throws Exception {
        ThreadPoolExecutor pool = one();
        AtomicReference<@Nullable Thread> runs = new AtomicReference<>();
        assertTrue(isReportedWhen(pool, () -> AgentConcurrencyUtilHooks.submit(pool, (Runnable) () -> {
            runs.set(Thread.currentThread());
            findInACatch();
        }), future -> {
            AgentConcurrencyUtilHooks.shutdown(pool);
            Thread interrupted = runs.get();
            assertTrue(interrupted != null);
            Thread third = thread(() -> AgentThreadHooks.threadInterrupt(interrupted));
            third.start();
            third.join();
        }));
    }

    @Test
    @DisplayName("the hooks do what the calls do")
    void theCallsAreMade() throws InterruptedException {
        AgentThreadHooks.threadInterrupt(Thread.currentThread());
        assertTrue(AgentThreadHooks.threadIsInterrupted(Thread.currentThread()));
        assertTrue(Thread.interrupted());
        assertFalse(AgentThreadHooks.threadIsInterrupted(Thread.currentThread()));
        AtomicReference<String> called = new AtomicReference<>("");
        Thread own = new Thread() {
            @Override
            public void interrupt() {
                called.updateAndGet(so -> so + "interrupt");
            }

            @Override
            public boolean isInterrupted() {
                called.updateAndGet(so -> so + " asked");
                return true;
            }
        };
        AgentThreadHooks.threadInterrupt(own);
        assertTrue(AgentThreadHooks.threadIsInterrupted(own));
        assertEquals("interrupt asked", called.get());
    }
}
