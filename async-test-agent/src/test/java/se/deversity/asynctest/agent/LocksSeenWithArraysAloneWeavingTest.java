package se.deversity.asynctest.agent;

import com.example.agentfixture.ArrayCounterBean;
import com.example.agentfixture.SignalledMonitorWaiterBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.Preset;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntConsumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * With {@code arrays=true} alone, an array element written under a {@code ReentrantLock} is guarded, as a
 * field is with {@code fields=true} alone ({@link LocksSeenWithFieldsAloneWeavingTest}). A class of its own
 * because {@code selfAttach} is at-most-once per JVM.
 */
@Tag("e2e")
class LocksSeenWithArraysAloneWeavingTest {

    private static final int WORKERS = 4;
    private static final int BUMPS = 200;

    @BeforeAll
    static void attachWithArrayWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,arrays=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** Runs {@code bump} {@link #BUMPS} times on each of {@link #WORKERS} threads at once. */
    private static List<String> findings(IntConsumer bump) throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            CountDownLatch registered = new CountDownLatch(WORKERS);
            CountDownLatch done = new CountDownLatch(WORKERS);
            for (int w = 0; w < WORKERS; w++) {
                int worker = w;
                new Thread(() -> {
                    workers.add(Thread.currentThread().threadId());
                    registered.countDown();
                    try {
                        assertTrue(registered.await(10, TimeUnit.SECONDS));
                        for (int i = 0; i < BUMPS; i++) {
                            bump.accept(worker);
                        }
                    } catch (Throwable t) { // NOPMD - reported to the test thread below
                        failed.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }, "array-worker").start();
            }
            assertTrue(done.await(20, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        if (failed.get() != null) {
            throw new AssertionError("a worker failed, so nothing was measured", failed.get());
        }
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream().toList();
    }

    private static boolean mentions(List<String> findings, String element) {
        return findings.stream().anyMatch(f -> f.contains(element));
    }

    @Test
    @DisplayName("an element bumped under a ReentrantLock is guarded, and one bumped under nothing is not")
    void aLockGuardedElementIsSilent() throws InterruptedException {
        int[] bare = new int[1];
        assertTrue(mentions(findings(w -> ArrayCounterBean.bumpShared(bare)), "int[0]"), "the twin with no lock");

        ReentrantLock lock = new ReentrantLock();
        int[] guarded = new int[1];
        List<String> findings = findings(w -> ArrayCounterBean.bumpUnderReentrantLock(guarded, lock));
        assertEquals(List.of(), findings, "every access holds the lock");
        assertEquals(WORKERS * BUMPS, guarded[0], "the lock guards the count");
    }

    /** {@code arrays=true} weaves monitor entries too, so the schedule must hear of the wait (#2218). */
    @Test
    @DisplayName("a controlled schedule hears that Object.wait lets its monitor go")
    void aWaitersMonitorDoesNotStallAControlledRound() {
        Map<Integer, SignalledMonitorWaiterBean> beans = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        assertDoesNotThrow(() -> AsyncTestRunner.run(
                AsyncTestConfig.builder().threads(3).invocations(30).controlledSchedule(true).runSeed(1869L)
                        .preset(Preset.NONE).timeoutMs(20_000).licenseMockMode(true).build(), () -> {
                    int body = bodies.getAndIncrement();
                    SignalledMonitorWaiterBean bean =
                            beans.computeIfAbsent(body / 3, r -> new SignalledMonitorWaiterBean());
                    switch (body % 3) {
                        case 0 -> bean.await(body / 3 % 3);
                        case 1 -> bean.spin();
                        default -> bean.signal();
                    }
                }));
    }
}
