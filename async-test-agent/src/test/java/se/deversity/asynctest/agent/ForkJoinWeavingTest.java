package se.deversity.asynctest.agent;

import com.example.agentfixture.ForkJoinBean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinTask;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.await;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.meet;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onAWorker;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onWorkers;

/**
 * A {@code RecursiveTask} or {@code RecursiveAction} of the program's own is part of the run that handed it over, comes
 * after what that thread had done, and before whoever finds it done (#2290).
 */
@Tag("e2e")
class ForkJoinWeavingTest {

    /** The ways that run one update after the other, or have the caller help. */
    private static final Set<ForkJoinBean.Way> ONE_AT_A_TIME =
            Set.of(ForkJoinBean.Way.INVOKE, ForkJoinBean.Way.QUIETLY_INVOKE, ForkJoinBean.Way.POOL_INVOKE);

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        HandedOverTasksWeavingTest.attachWithFieldAndCollectionWeaving();
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    private interface PoolCall {
        int run(ForkJoinPool pool) throws Exception;
    }

    private static List<String> onAPool(PoolCall call) throws InterruptedException {
        ForkJoinPool pool = new ForkJoinPool(4);
        try {
            return onAWorker(() -> call.run(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a task comes after what its forker did before, and before what whoever finds it done does then")
    void aTaskIsOrderedOnBothSides() throws InterruptedException {
        Map<ForkJoinBean.Way, List<String>> reported = new EnumMap<>(ForkJoinBean.Way.class);
        for (ForkJoinBean.Way how : ForkJoinBean.Way.values()) {
            List<String> findings = onAPool(pool -> new ForkJoinBean().updateOnBothSides(pool, how));
            if (!findings.isEmpty()) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported);
    }

    @Test
    @DisplayName("a race between two tasks is reported however they are handed over")
    void aRaceBetweenTwoTasksIsReported() throws InterruptedException {
        List<ForkJoinBean.Way> silent = new ArrayList<>();
        for (ForkJoinBean.Way how : ForkJoinBean.Way.values()) {
            if (ONE_AT_A_TIME.contains(how)) {
                continue; // there is no race
            }
            CyclicBarrier both = new CyclicBarrier(2);
            if (onAPool(pool -> new ForkJoinBean().updateInTwoTasks(pool, how, () -> meet(both))).isEmpty()) {
                silent.add(how);
            }
        }
        assertEquals(List.of(), silent, "nothing orders the two");
        CyclicBarrier both = new CyclicBarrier(2);
        assertFalse(onAPool(pool -> new ForkJoinBean().updateBesideAForkedTask(pool, () -> meet(both))).isEmpty(),
                "nothing orders a forked task and its forker before the join");
    }

    @Test
    @DisplayName("a task that failed or was completed by hand comes before whoever hears of it, a cancelled one does not")
    void anEndIsHeard() throws InterruptedException {
        Map<ForkJoinBean.Ending, List<String>> reported = new EnumMap<>(ForkJoinBean.Ending.class);
        for (ForkJoinBean.Ending how : ForkJoinBean.Ending.values()) {
            List<String> findings = onAPool(pool -> new ForkJoinBean().updateAfterTheEnd(pool, how));
            if (!findings.isEmpty()) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported);
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch updated = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        assertFalse(onAPool(pool -> new ForkJoinBean().updateBesideACancelledTask(pool, begun::countDown, () -> await(begun),
                () -> await(updated), updated::countDown, ended::countDown, () -> await(ended))).isEmpty(),
                "a cancel does not wait for a task that has begun");
    }

    @Test
    @DisplayName("a task taken out of a pool's queue and run by the one that took it comes after whoever put it there")
    void aTaskTakenOutOfAQueueIsOrdered() throws InterruptedException {
        ForkJoinPool one = new ForkJoinPool(1);
        CountDownLatch begun = new CountDownLatch(1);
        CountDownLatch submitted = new CountDownLatch(1);
        ForkJoinBean shared = new ForkJoinBean();
        try {
            assertEquals(List.of(), onWorkers(() -> {
                await(begun);
                return shared.updateAndSubmit(one, submitted::countDown);
            }, () -> shared.updateInATaskTakenOut(one, begun::countDown, () -> await(submitted))));
        } finally {
            one.shutdownNow();
        }
    }

    @Test
    @DisplayName("work divided over and over is quiet, with a compute of its own, an unqualified invokeAll and method references")
    void dividedWorkIsQuiet() throws InterruptedException {
        for (int i = 0; i < 20; i++) {
            assertEquals(List.of(), onAPool(pool -> new ForkJoinBean().sumInHalves(pool, 500)));
        }
    }

    @Test
    @DisplayName("a pool that is quiescent, or has ended, orders its tasks before whoever waited for that")
    void aQuietPoolOrdersItsTasks() throws InterruptedException {
        for (boolean ends : new boolean[] {true, false}) {
            assertEquals(List.of(), onAPool(pool -> new ForkJoinBean().updateOnceThePoolIsQuiet(pool, ends)), "ends: " + ends);
        }
        for (int i = 0; i < 20; i++) { // now a pool thread runs the task, now the one that waits
            assertEquals(List.of(), onAWorker(() -> new ForkJoinBean().updateOnceTheCommonPoolIsQuiet()), "the common pool");
        }
    }

    @Test
    @DisplayName("a pool that says it is quiescent orders its tasks before whoever asked")
    void aPoolThatSaysSoOrdersItsTasks() throws InterruptedException {
        assertEquals(List.of(), onAPool(pool -> new ForkJoinBean().updateOnceThePoolSaysSo(pool)));
    }

    @Test
    @DisplayName("a class whose compute() is empty is woven as any other")
    void anEmptyComputeIsWoven() throws InterruptedException {
        CyclicBarrier both = new CyclicBarrier(2);
        assertFalse(onAPool(pool -> new ForkJoinBean().raceBesideAnEmptyCompute(pool, () -> meet(both))).isEmpty());
    }

    @Test
    @DisplayName("a task that is not followed is nobody's either when a thread runs it that waits inside one that is")
    void anUnfollowedTaskIsNobodys() throws InterruptedException {
        AtomicInteger helped = new AtomicInteger();
        for (int i = 0; i < 20; i++) {
            CountDownLatch forked = new CountDownLatch(1);
            ForkJoinPool two = new ForkJoinPool(2);
            try {
                assertEquals(List.of(), onAWorker(() -> {
                    int ran = new ForkJoinBean().updateInAnUnfollowedTask(two, forked::countDown, () -> await(forked),
                            ForkJoinWeavingTest::waitUnseen);
                    helped.addAndGet(ran == 1 ? 1 : 0);
                    return ran;
                }));
            } finally {
                two.shutdownNow();
            }
        }
        assertTrue(helped.get() > 0, "the thread that waited never ran the task");
    }

    private static void waitUnseen(ForkJoinTask<?> task) {
        while (!task.isDone()) {
            Thread.onSpinWait();
        }
    }

    @Test
    @DisplayName("a pool thread is the run's no longer once a task has failed on it")
    void aFailedTaskGivesItsThreadBack() throws InterruptedException {
        ForkJoinPool one = new ForkJoinPool(1);
        try {
            ForkJoinBean shared = new ForkJoinBean();
            assertEquals(List.of(), onAWorker(() -> {
                int failed = new ForkJoinBean().failInThePool(one);
                shared.update();
                one.submit(shared::update).get(); // by this test, which is not woven: nobody's work
                return failed;
            }));
        } finally {
            one.shutdownNow();
        }
    }
}
