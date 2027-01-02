package se.deversity.asynctest.agent;

import com.example.agentfixture.OwnSchedulerBean;
import com.example.agentfixture.OwnSchedulerBean.Kind;
import com.example.agentfixture.OwnSchedulerBean.Way;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.meet;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onAWorker;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onWorkers;

/**
 * A task is part of the run that gave it to a scheduler when that is a class of the program's own, unless the class has a
 * method that is handed each task and that the agent did not rewrite (#2294).
 */
@Tag("e2e")
class OwnSchedulerWeavingTest {

    private static final List<Way> WITH_A_DELAY =
            List.of(Way.SCHEDULE, Way.SCHEDULE_CALLABLE, Way.AT_FIXED_RATE, Way.WITH_FIXED_DELAY);

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        HandedOverTasksWeavingTest.attachWithFieldAndCollectionWeaving();
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    private interface PoolCall {
        List<String> on(ScheduledExecutorService pool) throws InterruptedException;
    }

    /** The schedulers whose tasks are followed. A {@code ForkJoinPool} is one since JDK 25. */
    private static Map<String, Supplier<ScheduledExecutorService>> followed() {
        Map<String, Supplier<ScheduledExecutorService>> followed = new LinkedHashMap<>();
        for (Kind kind : List.of(Kind.NOTHING, Kind.AFTER_EXECUTE, Kind.DECORATES)) {
            followed.put(kind.name(), () -> OwnSchedulerBean.scheduler(kind));
        }
        if (ScheduledExecutorService.class.isAssignableFrom(ForkJoinPool.class)) {
            followed.put("FORK_JOIN", () -> {
                ExecutorService pool = new ForkJoinPool(2);
                return (ScheduledExecutorService) pool;
            });
        }
        return followed;
    }

    /** {@return the schedulers and ways for which {@code call} found something, or nothing when that is {@code wrong}} */
    private static List<String> wrong(boolean found, List<Way> ways, java.util.function.Function<Way, PoolCall> call)
            throws InterruptedException {
        List<String> wrong = new ArrayList<>();
        for (Map.Entry<String, Supplier<ScheduledExecutorService>> kind : followed().entrySet()) {
            for (Way way : ways) {
                ScheduledExecutorService pool = kind.getValue().get();
                try {
                    if (call.apply(way).on(pool).isEmpty() != found) {
                        wrong.add(kind.getKey() + " " + way);
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
        }
        return wrong;
    }

    @Test
    @DisplayName("a race between two tasks of a scheduler of the program's own is reported")
    void aRaceBetweenTwoTasksIsReported() throws InterruptedException {
        assertEquals(List.of(), wrong(false, List.of(Way.values()), way -> pool -> {
            CyclicBarrier both = new CyclicBarrier(2);
            return onAWorker(() -> new OwnSchedulerBean().updateInTwoTasks(pool, way, () -> meet(both)));
        }), "missed");
    }

    @Test
    @DisplayName("a task comes after what its caller wrote before, and before what the caller does once it is done")
    void aTaskIsOrderedOnBothSides() throws InterruptedException {
        assertEquals(List.of(), wrong(true, List.of(Way.values()),
                way -> pool -> onAWorker(() -> new OwnSchedulerBean().updateOnBothSides(pool, way))), "reported");
    }

    @Test
    @DisplayName("whoever finds a task cancelled by the shutdown comes after what was done before that, and no more")
    void aTaskThatTheShutdownCancelledIsOrdered() throws InterruptedException {
        for (boolean late : List.of(false, true)) {
            assertEquals(List.of(), wrong(!late, WITH_A_DELAY, way -> pool -> {
                OwnSchedulerBean bean = new OwnSchedulerBean();
                return pool instanceof ForkJoinPool && List.of(Way.SCHEDULE, Way.SCHEDULE_CALLABLE).contains(way)
                        ? late ? List.of("not asked") : List.of() // it runs a delayed one all the same
                        : onWorkers(() -> bean.shutDownWithATaskLeft(pool, way, late), bean::updateOnceItIsCancelled);
            }), "updated after the shutdown: " + late);
        }
    }

    @Test
    @DisplayName("whoever finds a task cancelled since its pool was told so after the shutdown comes after that, and no more")
    void aTaskThatThePolicyCancelledIsOrdered() throws InterruptedException {
        for (boolean late : List.of(false, true)) {
            List<Way> wrong = new ArrayList<>();
            for (Way way : WITH_A_DELAY) {
                ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
                try {
                    OwnSchedulerBean bean = new OwnSchedulerBean();
                    if (onWorkers(() -> bean.tellToCancelTheTaskLeft(pool, way, late), bean::updateOnceItIsCancelled).isEmpty() == late) {
                        wrong.add(way);
                    }
                } finally {
                    pool.shutdownNow();
                }
            }
            assertEquals(List.of(), wrong, "updated after the pool was told: " + late);
        }
    }

    @Test
    @DisplayName("a scheduler that is handed each task is handed the caller's own")
    void anOverrideIsHandedTheCallersTask() throws Exception {
        Runnable task = () -> { };
        Callable<Integer> answering = () -> 1;
        for (Kind kind : List.of(Kind.DECORATES, Kind.SCHEDULES)) {
            ScheduledExecutorService pool = OwnSchedulerBean.scheduler(kind);
            try {
                List<Object> given = new ArrayList<>();
                assertEquals(List.of(), onAWorker(() -> {
                    given.addAll(OwnSchedulerBean.givenTo(pool, task, answering));
                    return 1;
                }));
                assertEquals(List.of(task, answering, task), given, kind.name());
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
