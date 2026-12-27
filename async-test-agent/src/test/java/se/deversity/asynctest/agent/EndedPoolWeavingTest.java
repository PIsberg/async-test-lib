package se.deversity.asynctest.agent;

import com.example.agentfixture.EndedPoolBean;
import com.example.agentfixture.EndedPoolBean.Asks;
import com.example.agentfixture.EndedPoolBean.Box;
import com.example.agentfixture.EndedPoolBean.NotingPool;
import com.example.agentfixture.EndedPoolBean.NotingScheduler;
import com.example.agentfixture.EndedPoolBean.OwnEndPool;
import com.example.agentfixture.EndedPoolBean.Updates;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.lang.ref.WeakReference;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.await;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onWorkers;

/** Whoever finds a pool shut down comes after what was done before, in an override of the pool's own too (#2290). */
@Tag("e2e")
class EndedPoolWeavingTest {

    private final EndedPoolBean bean = new EndedPoolBean();

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        HandedOverTasksWeavingTest.attachWithFieldAndCollectionWeaving();
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("what a pool's own shutdown or shutdownNow does before its super call comes before whoever finds the pool shut down")
    void anOverrideIsOrdered() throws InterruptedException {
        for (boolean now : List.of(false, true)) {
            for (boolean scheduler : List.of(false, true)) {
                Box box = new Box();
                ThreadPoolExecutor pool = scheduler ? new NotingScheduler(box) : new NotingPool(box, false);
                assertEquals(List.of(), onWorkers(() -> bean.end(pool, box, now, false),
                        () -> bean.updateOnceItIsShutDown(pool, box)), pool.getClass() + ", now: " + now);
            }
        }
    }

    @Test
    @DisplayName("what a pool's own shutdown does after its super call is ordered before nobody")
    void whatComesLateIsNot() throws InterruptedException {
        Box box = new Box();
        NotingPool pool = new NotingPool(box, true);
        assertFalse(onWorkers(() -> bean.end(pool, box, false, false), () -> bean.updateOnceItIsShutDown(pool, box)).isEmpty());
    }

    /** Waits, unwoven, until {@code pool} has ended. */
    private static void untilItEnded(ThreadPoolExecutor pool) {
        while (!pool.isTerminated()) {
            Thread.onSpinWait();
        }
    }

    private static void keepBusyUntilItIsStopped(ThreadPoolExecutor pool) {
        CountDownLatch busy = new CountDownLatch(1);
        pool.execute(() -> {
            busy.countDown();
            while (!Thread.currentThread().isInterrupted()) {
                LockSupport.park();
            }
        });
        await(busy);
    }

    @Test
    @DisplayName("whoever finds a pool ended comes after what it did of its own before the JDK's part of a close or a stop, and as it ended (#2294)")
    void whatAPoolDoesAsItEndsIsOrdered() throws InterruptedException {
        for (Updates updates : List.of(Updates.BEFORE_ITS_CLOSE, Updates.BEFORE_ITS_STOP, Updates.AS_IT_ENDS)) {
            for (boolean asks : List.of(true, false)) {
                Box box = new Box();
                OwnEndPool pool = new OwnEndPool(box, updates);
                if (updates == Updates.BEFORE_ITS_STOP) {
                    keepBusyUntilItIsStopped(pool); // or the shutdown before that is the end of it
                }
                List<String> reported = onWorkers(() -> bean.endAsItDoes(pool, updates),
                        () -> asks ? bean.updateOnceItHasEnded(pool, box, true) : bean.updateAfter(() -> untilItEnded(pool), box));
                assertEquals(asks, reported.isEmpty(), updates + ", asks: " + asks + ": " + reported);
            }
        }
        Box box = new Box();
        OwnEndPool pool = new OwnEndPool(box, Updates.AFTER_ITS_CLOSE);
        assertFalse(onWorkers(() -> bean.endAsItDoes(pool, Updates.AFTER_ITS_CLOSE), () -> bean.updateOnceItHasEnded(pool, box, true)).isEmpty(),
                "an update after the close is ordered before nobody");
    }

    @Test
    @DisplayName("a pool that asks itself by a super call how it stands comes after the thread that shut it down (#2294)")
    void aSuperCallThatAsksIsOrdered() throws InterruptedException {
        for (Asks asks : Asks.values()) {
            Box box = new Box();
            OwnEndPool pool = new OwnEndPool(box, Updates.NOWHERE);
            CountDownLatch busy = new CountDownLatch(1);
            CountDownLatch end = new CountDownLatch(asks == Asks.WHETHER_IT_IS_ENDING ? 1 : 0);
            pool.execute(() -> {
                busy.countDown();
                await(end);
            });
            await(busy);
            assertEquals(List.of(), onWorkers(() -> bean.end(pool, box, false, true), () -> pool.updateOnceItSaysSo(asks)), asks.name());
            end.countDown();
        }
    }

    @Test
    @DisplayName("whoever finds a stage failed that a pool refused to run since it was shut down comes after the shutdown (#2294)")
    void aRefusedStageIsOrdered() throws InterruptedException {
        for (boolean full : List.of(false, true)) {
            Box box = new Box();
            CountDownLatch end = new CountDownLatch(1);
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.SynchronousQueue<>());
            CompletableFuture<Integer> source = new CompletableFuture<>();
            CompletableFuture<Integer> stage = bean.stageOf(source, pool);
            if (full) { // so it is refused before, for want of a thread
                pool.execute(() -> await(end));
            }
            CountDownLatch refused = new CountDownLatch(1);
            List<String> reported = onWorkers(() -> {
                if (full) {
                    await(refused);
                }
                return bean.end(pool, box, false, true);
            }, () -> {
                int completed = bean.complete(source, () -> {
                    while (!full && !pool.isShutdown()) { // unwoven
                        Thread.onSpinWait();
                    }
                });
                refused.countDown();
                return completed;
            }, () -> bean.updateOnceItFailed(stage, box));
            end.countDown();
            assertEquals(!full, reported.isEmpty(), "full: " + full + ": " + reported);
        }
    }

    @Test
    @DisplayName("a rejection handler comes after the thread that shut its pool down, and so does the one it was called by")
    void aHandlerIsOrdered() throws InterruptedException {
        for (boolean lambda : List.of(false, true)) {
            Box box = new Box();
            ThreadPoolExecutor pool = bean.withAHandler(box, lambda);
            assertEquals(List.of(), onWorkers(() -> bean.end(pool, box, false, true),
                    () -> bean.executeOnceItIsShutDown(pool, box, () -> {
                        while (!pool.isShutdown()) { // unwoven
                            Thread.onSpinWait();
                        }
                    })), "lambda: " + lambda);
        }
    }

    @Test
    @DisplayName("a refusal that a completion service passes on comes after the thread that shut its pool down")
    void aCompletionServicesRefusalIsOrdered() throws InterruptedException {
        for (boolean value : List.of(false, true)) {
            Box box = new Box();
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>());
            assertEquals(List.of(), onWorkers(() -> bean.end(pool, box, false, true),
                    () -> bean.submitOnceItIsShutDown(pool, box, value, () -> {
                        while (!pool.isShutdown()) { // unwoven
                            Thread.onSpinWait();
                        }
                    })), "with a value: " + value);
        }
    }

    @Test
    @DisplayName("a periodic task's cancel is known to be its pool's when nobody has the wrapper left it was scheduled through")
    void aCollectedWrapperStillOrders() throws InterruptedException {
        Box box = new Box();
        AtomicReference<WeakReference<Object>> wrapper = new AtomicReference<>();
        CountDownLatch ended = new CountDownLatch(1);
        assertEquals(List.of(), onWorkers(() -> {
            int updated = bean.scheduleAndEnd(box, made -> wrapper.set(new WeakReference<>(made)));
            ended.countDown();
            return updated;
        }, () -> bean.updateOnceItWasCancelled(box, () -> {
            await(ended);
            for (int i = 0; i < 500 && wrapper.get().get() != null; i++) {
                System.gc();
                Thread.onSpinWait();
            }
            assertNull(wrapper.get().get(), "somebody still has the wrapper, so this shows nothing");
        })));
    }

    @Test
    @DisplayName("whoever finds a pool ended comes after the one that lost patience with it, after its shutdown")
    void aPoolStoppedAfterItsShutdownIsOrdered() throws InterruptedException {
        for (boolean ask : List.of(false, true)) {
            Box box = new Box();
            ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
                    new java.util.concurrent.LinkedBlockingQueue<>());
            CountDownLatch busy = new CountDownLatch(1);
            pool.execute(() -> {
                busy.countDown();
                await(new CountDownLatch(1)); // until it is interrupted
            });
            await(busy);
            CountDownLatch shutDown = new CountDownLatch(1);
            assertEquals(List.of(), onWorkers(() -> bean.endInTwoSteps(pool, box, shutDown::countDown), () -> {
                await(shutDown);
                return bean.updateOnceItHasEnded(pool, box, ask);
            }), "asks: " + ask);
        }
    }

    @Test
    @DisplayName("whoever finds a pool terminating comes after the thread that shut it down")
    void anEndingPoolIsOrdered() throws InterruptedException {
        CountDownLatch end = new CountDownLatch(1);
        Box box = new Box();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 1, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>());
        ForkJoinPool tasks = new ForkJoinPool(1);
        CountDownLatch busy = new CountDownLatch(2);
        Runnable goesOn = () -> {
            busy.countDown();
            boolean interrupted;
            do { // it outlives a shutdownNow
                try {
                    end.await();
                    interrupted = false;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            } while (interrupted);
        };
        pool.execute(goesOn);
        tasks.execute(goesOn);
        await(busy);
        try {
            assertEquals(List.of(), onWorkers(() -> bean.end(pool, box, false, true), () -> bean.updateOnceItEnds(pool, box)));
            assertEquals(List.of(), onWorkers(() -> bean.end(tasks, box), () -> bean.updateOnceItEnds(tasks, box)));
        } finally {
            end.countDown();
        }
    }
}
