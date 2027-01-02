package se.deversity.asynctest.agent;

import com.example.agentfixture.InterruptedBean;
import com.example.agentfixture.InterruptedBean.By;
import com.example.agentfixture.InterruptedBean.Finds;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.await;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onAWorker;

/** Whoever finds itself interrupted comes after what the interrupting thread did before that (JLS 17.4.4). */
@Tag("e2e")
class InterruptEdgeWeavingTest {

    /** The last two follow what they are given to execute outside a run of the library's as well, so a race in it shows here. */
    private static final List<Supplier<ExecutorService>> POOLS = List.of(
            () -> new ThreadPoolExecutor(2, 2, 1, TimeUnit.SECONDS, new LinkedBlockingQueue<>()),
            () -> new ScheduledThreadPoolExecutor(2), () -> new ForkJoinPool(2));

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        HandedOverTasksWeavingTest.attachWithFieldAndCollectionWeaving();
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    private static List<String> reported(Supplier<ExecutorService> pools, Finds finds, By by, boolean late) throws InterruptedException {
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        CountDownLatch end = new CountDownLatch(1);
        ExecutorService pool = pools.get();
        ThreadPoolExecutor full = new ThreadPoolExecutor(1, 1, 1, TimeUnit.SECONDS, new SynchronousQueue<>(),
                new ThreadPoolExecutor.CallerRunsPolicy());
        full.execute(() -> await(end)); // its one thread
        try {
            return onAWorker(() -> new InterruptedBean().updateAndInterrupt(pool, full, finds, by, begun::countDown, () -> await(begun),
                    ended::countDown, () -> await(ended), late));
        } finally {
            end.countDown();
            full.shutdown();
            pool.shutdownNow();
        }
    }

    /** {@return whether a cancel of a task that a {@code ForkJoinPool} runs interrupts it, which on JDK 21 it does not} */
    private static boolean aForkJoinPoolInterruptsWhatIsCancelled() throws InterruptedException {
        ForkJoinPool pool = new ForkJoinPool(1);
        try {
            CountDownLatch begun = new CountDownLatch(1);
            CountDownLatch interrupted = new CountDownLatch(1);
            Future<?> future = pool.submit(() -> {
                begun.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.countDown();
                }
            });
            await(begun);
            future.cancel(true);
            return interrupted.await(1, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("work that finds itself interrupted comes after what the thread that interrupted it had done, and not after what it does then")
    void anInterruptOrders() throws InterruptedException {
        List<String> wrong = new ArrayList<>();
        boolean forkJoinCancels = aForkJoinPoolInterruptsWhatIsCancelled();
        for (Finds finds : Finds.values()) {
            for (By by : By.values()) {
                if (by == By.INVOKE_ALL_OUT_OF_TIME && finds != Finds.A_CATCH && finds != Finds.THE_FLAG) {
                    continue; // a second each
                }
                int forkJoinPools = by == By.CANCEL && !forkJoinCancels ? 0 : 1; // the last of them
                for (Supplier<ExecutorService> pools : POOLS.subList(0, 2 + forkJoinPools)) {
                    if (!reported(pools, finds, by, false).isEmpty()) {
                        wrong.add(by + " found by " + finds + " is reported");
                    }
                }
                for (Supplier<ExecutorService> pools : POOLS.subList(1, 2 + forkJoinPools)) {
                    if (reported(pools, finds, by, true).isEmpty()) {
                        // What was not drained was not judged: this failed once on CI, and did not say where (#2385).
                        long left = TelemetryRegistry.buffer().publishedCount() - TelemetryRegistry.buffer().drainedCount();
                        wrong.add(by + " found by " + finds + " hides the update after it, on pool " + POOLS.indexOf(pools)
                                + ", with " + left + " events not drained");
                    }
                }
            }
        }
        assertEquals(List.of(), wrong);
    }
}
