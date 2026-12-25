package se.deversity.asynctest.agent;

import com.example.agentfixture.NarrowedCallsBean;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.ForkJoinPool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.meet;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onWorkers;

/**
 * A {@code ForkJoinPool} returns a {@code ForkJoinTask} from {@code submit} and a {@code DelayQueue} takes and returns
 * a {@code Delayed}, so a call on a variable of that type has a descriptor of its own. It is followed as any other
 * submit, put or take.
 */
@Tag("e2e")
class NarrowedCallsWeavingTest {

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        HandedOverTasksWeavingTest.attachWithFieldAndCollectionWeaving();
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("a task submitted to a ForkJoinPool variable is the run's: a race with it is reported, an ordered one is not")
    void aForkJoinPoolsSubmitIsFollowed() throws InterruptedException {
        ForkJoinPool pool = new ForkJoinPool(2);
        try {
            Map<NarrowedCallsBean.Submit, List<String>> reported = new EnumMap<>(NarrowedCallsBean.Submit.class);
            List<NarrowedCallsBean.Submit> silent = new ArrayList<>();
            for (NarrowedCallsBean.Submit how : NarrowedCallsBean.Submit.values()) {
                List<String> findings = onWorkers(() -> new NarrowedCallsBean().updateOnBothSides(pool, how));
                if (!findings.isEmpty()) {
                    reported.put(how, findings);
                }
                CyclicBarrier both = new CyclicBarrier(2);
                if (onWorkers(() -> new NarrowedCallsBean().updateBeside(pool, how, () -> meet(both))).isEmpty()) {
                    silent.add(how);
                }
            }
            assertEquals(List.of(), silent, "nothing orders the task and whoever submitted it before the get");
            assertEquals(Map.of(), reported);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("whoever takes a value out of a DelayQueue variable comes after whoever put it there, and only up to there")
    void aDelayQueueHandsOver() throws InterruptedException {
        Map<NarrowedCallsBean.Through, List<String>> reported = new EnumMap<>(NarrowedCallsBean.Through.class);
        for (NarrowedCallsBean.Through how : NarrowedCallsBean.Through.values()) {
            DelayQueue<NarrowedCallsBean.Parcel> queue = new DelayQueue<>();
            NarrowedCallsBean bean = new NarrowedCallsBean();
            List<String> findings = onWorkers(() -> bean.send(queue, how), () -> bean.receive(queue, how));
            if (!findings.isEmpty()) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported);
        DelayQueue<NarrowedCallsBean.Parcel> queue = new DelayQueue<>();
        NarrowedCallsBean bean = new NarrowedCallsBean();
        CyclicBarrier both = new CyclicBarrier(2);
        assertFalse(onWorkers(() -> bean.sendAndGoOn(queue, () -> meet(both)), () -> bean.receiveBeside(queue, () -> meet(both)))
                .isEmpty(), "the sender goes on after the put");
    }
}
