package se.deversity.asynctest.agent;

import com.example.agentfixture.PollOrderBean;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A thread that asks, without waiting, whether another is through is ordered after it once the answer is yes, as
 * a wait that returned would order it: judged end to end, weaver, hooks, model and {@code AtomicityValidator}.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM and this one needs
 * {@code fields=true} and {@code collections=true}; {@code forkEvery=1} gives it its own JVM.
 */
@Tag("e2e")
class PollOrderWeavingTest {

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

    @Test
    @DisplayName("a poll that was told the other thread is through is ordered after it")
    void aPollThatWasToldIsOrdered() throws InterruptedException {
        Map<PollOrderBean.Poll, List<String>> reported = new EnumMap<>(PollOrderBean.Poll.class);
        for (PollOrderBean.Poll how : PollOrderBean.Poll.values()) {
            List<String> findings = onAWorker(() -> new PollOrderBean().updateAfterPolling(how));
            if (!findings.isEmpty()) {
                reported.put(how, findings);
            }
        }
        assertEquals(Map.of(), reported, "each read what the other thread stored after its write");
    }

    @Test
    @DisplayName("a poll that was told nothing yet orders nothing")
    void aPollThatWasToldNothingIsReported() throws InterruptedException {
        List<PollOrderBean.Poll> silent = new ArrayList<>();
        for (PollOrderBean.Poll how : PollOrderBean.Poll.values()) {
            CountDownLatch polled = new CountDownLatch(1);
            CountDownLatch told = new CountDownLatch(1);
            if (onAWorker(() -> new PollOrderBean().updateAfterPollingTooEarly(how, polled::countDown,
                    () -> await(polled), told::countDown, () -> await(told))).isEmpty()) {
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
}
