package se.deversity.asynctest.agent;

import com.example.agentfixture.EndedPoolBean;
import com.example.agentfixture.EndedPoolBean.Box;
import com.example.agentfixture.EndedPoolBean.NotingPool;
import com.example.agentfixture.EndedPoolBean.NotingScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
