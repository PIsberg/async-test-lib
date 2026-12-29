package se.deversity.asynctest.agent;

import com.example.agentfixture.CompleterBean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ForkJoinPool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.await;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.meet;
import static se.deversity.asynctest.agent.HandedOverTasksWeavingTest.onWorkers;

/**
 * A {@code CountedCompleter} is part of the run that handed it over, and comes before whatever its completion lets go on: the
 * {@code onCompletion} of a task above it, and whoever finds the topmost one done. A task that keeps its result in a field has
 * written it before whoever is given it reads it (#2293).
 */
@Tag("e2e")
class CountedCompleterWeavingTest {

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
        return onAPool("Box.value", call);
    }

    private static List<String> onAPool(String field, PoolCall call) throws InterruptedException {
        ForkJoinPool pool = new ForkJoinPool(4);
        try {
            return onWorkers(field, () -> call.run(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("parts that are added up once the last of them is done are quiet, whoever adds them")
    void aSumOfPartsIsQuiet() throws InterruptedException {
        Map<String, List<String>> reported = new LinkedHashMap<>();
        for (CompleterBean.Way how : CompleterBean.Way.values()) {
            for (int i = 0; i < 20; i++) {
                boolean invokes = i % 2 == 0;
                List<String> findings = onAPool("Sum.", pool -> new CompleterBean().sum(pool, how, 200, invokes));
                if (!findings.isEmpty()) {
                    reported.put(how + (invokes ? " invoked" : " submitted"), findings);
                }
            }
        }
        assertEquals(Map.of(), reported);
    }

    @Test
    @DisplayName("a part comes after who forked it, and before whoever finds the whole done, or failed")
    void aPartIsOrderedOnBothSides() throws InterruptedException {
        assertEquals(List.of(), onAPool(pool -> new CompleterBean().updateOnBothSides(pool)));
        for (boolean byHand : new boolean[] {true, false}) {
            assertEquals(List.of(), onAPool(pool -> new CompleterBean().updateAfterAFailure(pool, byHand)), "by hand: " + byHand);
        }
    }

    @Test
    @DisplayName("the part that completes the whole before the others comes before whoever waited, and the others do not")
    void aSearchThatEndsEarlyOrdersTheFinder() throws InterruptedException {
        for (boolean otherWrites : new boolean[] {false, true}) {
            CountDownLatch read = new CountDownLatch(1);
            CountDownLatch gone = new CountDownLatch(1);
            assertEquals(otherWrites, !onAPool(pool -> new CompleterBean().find(pool, () -> await(read), read::countDown,
                    gone::countDown, () -> await(gone), otherWrites)).isEmpty(), "the other part writes too: " + otherWrites);
        }
    }

    @Test
    @DisplayName("a race between two parts is reported")
    void aRaceBetweenTwoPartsIsReported() throws InterruptedException {
        CyclicBarrier both = new CyclicBarrier(2);
        assertFalse(onAPool(pool -> new CompleterBean().updateInTwoParts(pool, () -> meet(both))).isEmpty(),
                "nothing orders the two");
    }

    @Test
    @DisplayName("a part that the pending count leaves out comes before nobody")
    void anUncountedPartIsReported() throws InterruptedException {
        CountDownLatch updated = new CountDownLatch(1);
        assertFalse(onAPool(pool -> new CompleterBean().completeTooEarly(pool, updated::countDown, () -> await(updated)))
                .isEmpty(), "the whole did not wait for the part");
    }

    @Test
    @DisplayName("a task that keeps its result in a field is quiet however it is asked for it")
    void aKeptResultIsQuiet() throws InterruptedException {
        Map<CompleterBean.Asking, List<String>> reported = new LinkedHashMap<>();
        for (CompleterBean.Asking how : CompleterBean.Asking.values()) {
            for (int i = 0; i < 5; i++) {
                List<String> findings = onAPool("Kept.result", pool -> new CompleterBean().askForAKeptResult(pool, how));
                if (!findings.isEmpty()) {
                    reported.put(how, findings);
                }
            }
        }
        assertEquals(Map.of(), reported);
    }

    @Test
    @DisplayName("a result that is read without waiting for its task is reported")
    void aKeptResultReadTooEarlyIsReported() throws InterruptedException {
        CountDownLatch written = new CountDownLatch(1);
        assertFalse(onAPool("Kept.result", pool -> new CompleterBean().readAKeptResultTooEarly(pool, written::countDown, () -> await(written)))
                .isEmpty(), "nothing orders the two");
    }
}
