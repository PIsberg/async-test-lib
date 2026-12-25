package se.deversity.asynctest.agent;

import com.example.agentfixture.ClaimBean;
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
 * A compare-and-set that won read the value it expected, so what the thread that stored that value did before
 * comes before what the winner does next: judged end to end, weaver, hooks, model and {@code AtomicityValidator}.
 *
 * <p>Own class, because {@code selfAttach} is at most once per JVM and this one needs {@code fields=true} and
 * {@code collections=true}, which follows the thread the fixture starts; {@code forkEvery=1} gives it its own JVM.
 */
@Tag("e2e")
class ClaimWeavingTest {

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


    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(10, TimeUnit.SECONDS), "the other thread did not get there");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("whoever claims a state with a compare-and-set comes after what its store published")
    void aClaimOrders() throws InterruptedException {
        Map<ClaimBean.Form, List<String>> reported = new EnumMap<>(ClaimBean.Form.class);
        for (ClaimBean.Form form : ClaimBean.Form.values()) {
            List<String> findings = onAWorker(() -> new ClaimBean().updateOnceClaimed(form));
            if (!findings.isEmpty()) {
                reported.put(form, findings);
            }
        }
        assertEquals(Map.of(), reported, "the swap read what the other thread stored");
    }

    @Test
    @DisplayName("a claim does not order what the other thread did after its store")
    void aClaimOrdersNothingLater() throws InterruptedException {
        List<ClaimBean.Form> silent = new ArrayList<>();
        for (ClaimBean.Form form : ClaimBean.Form.values()) {
            CountDownLatch wrote = new CountDownLatch(1);
            if (onAWorker(() -> new ClaimBean().updateWhatWasSaidTooEarly(form, () -> await(wrote),
                    wrote::countDown)).isEmpty()) {
                silent.add(form);
            }
        }
        assertEquals(List.of(), silent, "the write came after the store the swap read");
    }

    @Test
    @DisplayName("taking a spinlock is not ordered by the one hand-off this run had")
    void aSpinlockIsLeftToTheLockset() throws InterruptedException {
        for (boolean asBoolean : new boolean[] {true, false}) {
            CountDownLatch released = new CountDownLatch(1);
            assertFalse(onAWorker(() -> new ClaimBean().updateOutsideTheLock(asBoolean, () -> await(released),
                    released::countDown)).isEmpty(), "the first update held no lock, asBoolean=" + asBoolean);
        }
    }
}
