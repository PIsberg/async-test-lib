package se.deversity.asynctest.agent;

import com.example.agentfixture.FutureOutcomeBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * What a done future says about the work behind it (#2288), judged end to end: weaver, hooks, model and
 * {@code AtomicityValidator}. The library's {@code FutureFinishedElsewhereTest} and {@code SkippedStageOrderTest}
 * hold the full matrix, driven through the hooks; here the calls are woven ones.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM and this one needs
 * {@code fields=true} and {@code collections=true}; {@code forkEvery=1} gives it its own JVM.
 */
@Tag("e2e")
class FutureOutcomeWeavingTest {

    @BeforeAll
    static void attachWithFieldAndCollectionWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true,collections=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** A fixture call that may throw. */
    private interface Call {
        int run() throws Exception;
    }

    /** Runs {@code call} on one worker of a fresh bridge, the way the runner feeds a round. */
    private static List<String> onAWorker(Call call) throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            Thread worker = new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    assertTrue(call.run() > 0, "the fixture reported an unexpected termination");
                } catch (Throwable t) { // NOPMD - reported to the test thread below
                    failed.set(t);
                }
            }, "run-worker");
            worker.start();
            worker.join(TimeUnit.SECONDS.toMillis(20));
            assertFalse(worker.isAlive(), "the worker did not finish");
            TelemetryRegistry.flush();
        }
        if (failed.get() != null) {
            throw new AssertionError("the worker failed, so nothing was measured", failed.get());
        }
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream().toList();
    }

    private static boolean mentionsTheBox(List<String> findings) {
        return findings.stream().anyMatch(f -> f.contains("Box.value"));
    }

    /** A fixture call on a pool of its own. */
    private interface PoolCall {
        int run(ExecutorService pool) throws Exception;
    }

    private static List<String> onAPool(PoolCall call) throws InterruptedException {
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            return onAWorker(() -> call.run(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("a task that cancels its own future is ordered before whoever finds it done")
    void aSelfCancelledTaskIsOrdered() throws InterruptedException {
        List<String> findings = onAPool(new FutureOutcomeBean()::updateAfterTheTaskCancelledItself);

        assertFalse(mentionsTheBox(findings), "the task wrote before its cancel. Findings were: " + findings);
    }

    @Test
    @DisplayName("a join behind an exceptionally nothing called is ordered after the task")
    void aSkippedHandlerIsOrdered() throws InterruptedException {
        List<String> findings = onAPool(new FutureOutcomeBean()::updateAfterASkippedHandler);

        assertFalse(mentionsTheBox(findings),
                "supplyAsync(..).exceptionally(..).join() returned the task's own value. Findings were: " + findings);
    }

    @Test
    @DisplayName("a join behind a stage the task's failure skipped is ordered after the task")
    void aSkippedStageIsOrdered() throws InterruptedException {
        List<String> findings = onAPool(new FutureOutcomeBean()::updateAfterASkippedStage);

        assertFalse(mentionsTheBox(findings), "the join threw what the task did. Findings were: " + findings);
    }

    @Test
    @DisplayName("an allOf completed by hand while its task runs orders nobody after the task")
    void anAbandonedAllOfIsReported() throws InterruptedException {
        CountDownLatch abandoned = new CountDownLatch(1);
        List<String> findings = onAPool(pool -> new FutureOutcomeBean().updateAfterAnAbandonedAllOf(pool,
                abandoned::countDown, () -> await(abandoned)));

        assertTrue(mentionsTheBox(findings),
                "the task wrote after the allOf was done, and nothing woven waits for it. Findings were: " + findings);
    }

    @Test
    @DisplayName("a poll that found the future done is ordered after its task")
    void aPollThatFoundItDoneIsOrdered() throws InterruptedException {
        Map<FutureOutcomeBean.Poll, List<String>> reported = new EnumMap<>(FutureOutcomeBean.Poll.class);
        for (FutureOutcomeBean.Poll how : FutureOutcomeBean.Poll.values()) {
            List<String> findings = onAPool(pool -> new FutureOutcomeBean().updateAfterPolling(pool, how));
            if (mentionsTheBox(findings)) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported, "each read the outcome, as a get would");
    }

    @Test
    @DisplayName("a poll that found the task running orders nothing")
    void aPollThatFoundItRunningIsReported() throws InterruptedException {
        List<FutureOutcomeBean.Poll> silent = new ArrayList<>();
        for (FutureOutcomeBean.Poll how : FutureOutcomeBean.Poll.values()) {
            CountDownLatch polled = new CountDownLatch(1);
            if (!mentionsTheBox(onAPool(pool -> new FutureOutcomeBean().updateAfterPollingTooEarly(pool, how,
                    polled::countDown, () -> await(polled))))) {
                silent.add(how);
            }
        }
        assertEquals(List.of(), silent, "each came before the write");
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("a long loop of asynchronous steps can be joined, as it can without the agent")
    void aLongAsynchronousLoopIsJoined() throws InterruptedException {
        onAWorker(() -> new FutureOutcomeBean().loop(20_000));
    }
}
