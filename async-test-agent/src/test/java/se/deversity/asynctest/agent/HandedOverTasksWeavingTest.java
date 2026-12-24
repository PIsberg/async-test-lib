package se.deversity.asynctest.agent;

import com.example.agentfixture.HandedOverBean;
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
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Work handed over through {@code invokeAll}, {@code invokeAny}, a one-shot {@code schedule},
 * {@code completeAsync} or an {@code ExecutorCompletionService} is the run's while it runs, and ordered as work
 * handed over with {@code submit} is (#2290): judged end to end, weaver, hooks, model and {@code AtomicityValidator}.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM and this one needs
 * {@code fields=true} and {@code collections=true}; {@code forkEvery=1} gives it its own JVM.
 */
@Tag("e2e")
class HandedOverTasksWeavingTest {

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
                    assertTrue(call.run() > 0, "the fixture reported an unexpected answer");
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
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream()
                .filter(finding -> finding.contains("Box.value")).toList();
    }

    /** A fixture call on a pool of its own. */
    private interface PoolCall {
        int run(ScheduledExecutorService pool) throws Exception;
    }

    private static List<String> onAPool(PoolCall call) throws InterruptedException {
        ScheduledExecutorService pool = Executors.newScheduledThreadPool(2);
        try {
            return onAWorker(() -> call.run(pool));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("work comes after what its caller wrote before handing it over, and before what the caller does once it is done")
    void aHandOverOrdersBothSides() throws InterruptedException {
        Map<HandedOverBean.Way, List<String>> reported = new EnumMap<>(HandedOverBean.Way.class);
        for (HandedOverBean.Way how : HandedOverBean.Way.values()) {
            List<String> findings = onAPool(pool -> new HandedOverBean().updateOnBothSides(pool, how));
            if (!findings.isEmpty()) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported, "the caller waited for each");
    }

    @Test
    @DisplayName("a race between two pieces of work is reported however they are handed over (#2290)")
    void aRaceBetweenTwoPiecesIsReported() throws InterruptedException {
        List<HandedOverBean.Way> silent = new ArrayList<>();
        for (HandedOverBean.Way how : HandedOverBean.Way.values()) {
            CyclicBarrier both = new CyclicBarrier(2);
            if (how == HandedOverBean.Way.COMPLETE_ASYNC) {
                continue; // the common pool may have one thread; the caller's side is in the test below
            }
            if (onAPool(pool -> new HandedOverBean().updateInTwoPieces(pool, how, () -> meet(both))).isEmpty()) {
                silent.add(how);
            }
        }
        assertEquals(List.of(), silent, "nothing orders the two");
    }

    @Test
    @DisplayName("work a timed invokeAll gave up on is not ordered before its caller")
    void workGivenUpOnIsReported() throws InterruptedException {
        CountDownLatch gaveUp = new CountDownLatch(1);
        CountDownLatch wrote = new CountDownLatch(1);
        assertFalse(onAPool(pool -> new HandedOverBean().updateAfterGivingUp(pool, gaveUp::countDown,
                () -> await(gaveUp), wrote::countDown, () -> await(wrote))).isEmpty(), "it ran on");
    }

    @Test
    @DisplayName("invokeAny orders its caller after the work whose value it returned, not after one still running")
    void theLoserOfInvokeAnyIsReported() throws InterruptedException {
        CountDownLatch won = new CountDownLatch(1);
        CountDownLatch wrote = new CountDownLatch(1);
        CyclicBarrier both = new CyclicBarrier(2);
        assertFalse(onAPool(pool -> new HandedOverBean().updateBesideTheLoser(pool, () -> meet(both), won::countDown,
                () -> await(won), wrote::countDown, () -> await(wrote))).isEmpty(), "it ran on");
    }

    private static void meet(CyclicBarrier both) {
        try {
            both.await(10, TimeUnit.SECONDS);
        } catch (Exception e) { // NOPMD AvoidCatchingGenericException - the fixture then fails, which fails the test
            throw new IllegalStateException(e);
        }
    }

    /** Waits through the interrupt a cancelled task gets: it must run on. */
    private static void await(CountDownLatch latch) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (latch.getCount() > 0) {
            assertTrue(System.nanoTime() < deadline, "waited 10 s in vain");
            Thread.onSpinWait();
        }
    }
}
