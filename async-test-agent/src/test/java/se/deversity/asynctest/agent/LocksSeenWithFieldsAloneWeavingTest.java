package se.deversity.asynctest.agent;

import com.example.agentfixture.DirectFieldMutationBean;
import com.example.agentfixture.LockGuardedCounters;
import com.example.agentfixture.ReadLockWritingBean;
import com.example.agentfixture.ReadWriteLockBean;
import com.example.agentfixture.SignalledMonitorWaiterBean;
import com.example.agentfixture.SignalledWaiterBean;
import com.example.agentfixture.StampedLockBean;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AgentThreadHooks;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;
import se.deversity.asynctest.Preset;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * With {@code fields=true} alone the agent sees {@code java.util.concurrent} locks too (#1869). It
 * wove them only with {@code collections=true}, so a field written under a {@code ReentrantLock} was
 * reported as written with no lock: a false finding on correct code.
 *
 * <p>{@link LockModelWeavingEndToEndTest} runs the same shapes with both options. A class of its own
 * because {@code selfAttach} is at-most-once per JVM.
 */
@Tag("e2e")
class LocksSeenWithFieldsAloneWeavingTest {

    @BeforeAll
    static void attachWithFieldWeavingAlone() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported, "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");
        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    /** Runs {@code work} 200 times on each of two threads with the bridge active, then analyzes. */
    private static AtomicityValidator.AtomicityReport drive(Runnable work) throws Exception {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workerThreadIds = ConcurrentHashMap.newKeySet();
        CountDownLatch done = new CountDownLatch(2);
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workerThreadIds::contains)) {
            for (int t = 0; t < 2; t++) {
                new Thread(() -> {
                    workerThreadIds.add(Thread.currentThread().threadId());
                    for (int i = 0; i < 200; i++) {
                        work.run();
                    }
                    done.countDown();
                }, "fields-alone-worker-" + t).start();
            }
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        return validator.analyzeAtomicity();
    }

    @Test
    @DisplayName("fields written under a ReentrantLock, a write lock or a write stamp are guarded")
    void aLockGuardedFieldIsSilent() throws Exception {
        LockGuardedCounters reentrant = new LockGuardedCounters();
        ReadWriteLockBean readWrite = new ReadWriteLockBean();
        StampedLockBean stamped = new StampedLockBean();
        AtomicityValidator.AtomicityReport report = drive(() -> {
            reentrant.incrementUnderLock();
            readWrite.increment();
            readWrite.current();
            stamped.increment();
            stamped.current();
        });

        assertFalse(report.hasIssues(), "every access holds its lock. Findings: "
                + report.unsafeFieldAccesses + report.totcouRaces);
    }

    @Test
    @DisplayName("a field written under a lock that excludes nobody, or under none, is still reported")
    void anUnguardedFieldIsStillReported() throws Exception {
        ReadLockWritingBean shared = new ReadLockWritingBean();
        assertTrue(drive(shared::increment).hasIssues(), "a read lock guards no write");

        DirectFieldMutationBean bare = new DirectFieldMutationBean();
        AtomicityValidator.AtomicityReport report = drive(bare::increment);
        assertTrue(report.unsafeFieldAccesses.stream().anyMatch(f -> f.contains("DirectFieldMutationBean.count")),
                "Findings were: " + report.unsafeFieldAccesses);
        assertTrue(report.unsafeFieldAccesses.stream().noneMatch(f -> f.contains("did not see a ReentrantLock")),
                "the locks are seen now, so the finding must not say they were not: " + report.unsafeFieldAccesses);
    }

    /**
     * A schedule that kept the waiter's lock, since no woven await handed it back, would never grant it to
     * the signaller while the spinner can run, and the round would time out.
     */
    @Test
    @DisplayName("a controlled schedule does not keep the lock of a worker parked in Condition.await")
    void aWaitersLockDoesNotStallAControlledRound() {
        Map<Integer, SignalledWaiterBean> beans = new ConcurrentHashMap<>();
        AtomicInteger bodies = new AtomicInteger();
        assertDoesNotThrow(() -> AsyncTestRunner.run(
                AsyncTestConfig.builder().threads(3).invocations(20).controlledSchedule(true).runSeed(1869L)
                        .preset(Preset.NONE).timeoutMs(20_000).licenseMockMode(true).build(), () -> {
                    int body = bodies.getAndIncrement();
                    SignalledWaiterBean bean = beans.computeIfAbsent(body / 3, r -> new SignalledWaiterBean());
                    switch (body % 3) {
                        case 0 -> bean.await();
                        case 1 -> bean.spin();
                        default -> bean.signal();
                    }
                }));
    }

    /** The monitor twin of the test above: here the woven wait hands the hold back (#2218). */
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

    @Test
    @DisplayName("the library is told that lock calls are woven, and that thread calls are not")
    void theLibraryKnowsWhatIsWoven() {
        TelemetryRegistry.start(); // lockCallsUnseen() answers false whatever is woven while it is stopped
        assertFalse(AgentThreadHooks.lockCallsUnseen(), "fields=true weaves lock calls");
        assertFalse(AgentThreadHooks.isThreadWeavingInstalled(),
                "setDaemon is woven only with collections=true, and the daemon detectors rely on that answer");
    }
}
