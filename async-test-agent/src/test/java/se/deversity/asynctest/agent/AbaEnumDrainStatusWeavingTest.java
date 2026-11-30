package se.deversity.asynctest.agent;

import com.example.agentfixture.DrainStatusMachine;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.diagnostics.ABAProblemDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The drain-status state machine of ConcurrentLinkedHashMap, woven, stays out of
 * {@code ABAProblemDetector}'s report (#1600). Its constants have bodies, so their class is not an
 * enum to {@code Class.isEnum()} and was judged able to carry state; and each worker's own
 * {@code lazySet} after its read left the read standing, so the worker's later
 * {@code compareAndSet} was judged against it. Together they made a VERDICT at HIGH on correct
 * code. The detector still reports a real A-B-A through the same woven calls:
 * {@code AbaAgentFeedWeavingTest} and {@code AbaSlotFeedWeavingTest}.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class AbaEnumDrainStatusWeavingTest {

    private static final int THREADS = 6;
    private static final int CALLS = 3_000;

    @BeforeAll
    static void attachWithFieldWeaving() {
        boolean supported;
        try {
            ByteBuddyAgent.install();
            supported = true;
        } catch (Throwable t) { // NOPMD - broad by design: any attach failure means "unsupported"
            supported = false;
        }
        assumeTrue(supported,
                "self-attach not permitted (run with -Djdk.attach.allowAttachSelf=true)");

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,fields=true");
    }

    @Test
    @DisplayName("#1600: a drain status held in an enum with constant bodies draws no ABA finding")
    void theDrainStatusMachineIsNotAnAba() throws Exception {
        AsyncTestContext context = new AsyncTestContext(AsyncTestConfig.builder().detectAll(true).build());
        DrainStatusMachine machine = new DrainStatusMachine();
        CyclicBarrier start = new CyclicBarrier(THREADS);
        List<Thread> workers = new ArrayList<>();
        List<Throwable> failures = new ArrayList<>();
        for (int i = 0; i < THREADS; i++) {
            Thread worker = new Thread(() -> {
                AsyncTestContext.install(context);
                try {
                    start.await();
                    for (int call = 0; call < CALLS; call++) {
                        machine.readAndDrain();
                    }
                } catch (Exception | Error e) { // NOPMD - reported by the assertion below
                    synchronized (failures) {
                        failures.add(e);
                    }
                } finally {
                    AsyncTestContext.uninstall();
                }
            }, "drain-" + i);
            worker.start();
            workers.add(worker);
        }
        for (Thread worker : workers) {
            worker.join();
        }
        assertTrue(failures.isEmpty(), "a worker failed: " + failures);
        AsyncTestContext.install(context);
        try {
            ABAProblemDetector.ABAReport report = AsyncTestContext.abaProblemDetector().analyzeABA();
            assertFalse(report.variablesWithCycles.isEmpty(), "no cycle of the drain status was counted, "
                    + "so its woven calls never reached the detector and a silent report proves nothing");
            assertFalse(report.hasIssues(), "an enum constant comes back as itself, and a worker's "
                    + "compare-and-set follows its own store, not its earlier read: " + report);
        } finally {
            AsyncTestContext.uninstall();
        }
    }
}
