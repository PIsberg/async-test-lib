package se.deversity.asynctest.agent;

import com.example.agentfixture.MonitorGuardedHelperArrayBean;
import com.example.agentfixture.PooledScratchFinder;
import net.bytebuddy.agent.ByteBuddyAgent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.diagnostics.AtomicityValidator;
import se.deversity.asynctest.telemetry.TelemetryBridge;
import se.deversity.asynctest.telemetry.TelemetryRegistry;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An object handed over through an array slot read and written under one monitor (#1596), end to
 * end: weaver, hooks, happens-before model and {@code AtomicityValidator}. The array form of
 * #1247's guarded field: an object pool keeps its objects in an array, so the hand-off is an
 * {@code AASTORE} and an {@code AALOAD}, not a field store and load.
 *
 * <p>The case that orders has twins that keep their finding: the object used again after it went
 * back to the pool, and an element read with no monitor held.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class GuardedArrayHandOffWeavingTest {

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

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    @Test
    @DisplayName("an object taken from a pool array under the monitor it was put back under is ordered after its last owner")
    void aPooledHandOffOrdersTheNextOwner() throws InterruptedException {
        PooledScratchFinder finder = new PooledScratchFinder();
        List<String> findings = findings(() -> finder.find(String.class), () -> finder.find(Integer.class));
        assertEquals(1, finder.take().uses - 1, "the second lookup reused the pooled scratch, or nothing was measured");
        assertFalse(findings.stream().anyMatch(f -> f.contains("Scratch")),
                "the second owner took the scratch from the pool array under the monitor the first "
                        + "put it back under, so its writes follow the first owner's. Findings were: "
                        + findings);
    }

    @Test
    @DisplayName("an object used again after it went back to the pool keeps its finding")
    void aUseAfterGivingBackIsStillARace() throws InterruptedException {
        PooledScratchFinder finder = new PooledScratchFinder();
        List<String> findings = findings(() -> finder.findThenKeepUsing(String.class),
                () -> finder.find(Integer.class));
        assertTrue(findings.stream().anyMatch(f -> f.contains("Scratch.uses")),
                "the first owner's write after giving the scratch back comes after its release, so "
                        + "the next owner acquired nothing that orders it. Findings were: " + findings);
    }

    @Test
    @DisplayName("a pooled object read with no monitor held keeps its finding")
    void aPeekWithoutTheMonitorOrdersNothing() throws InterruptedException {
        PooledScratchFinder finder = new PooledScratchFinder();
        int[] read = new int[1];
        List<String> findings = findings(() -> finder.find(String.class),
                () -> read[0] = finder.bumpPeekedWithoutTheMonitor());
        assertEquals(2, read[0], "the reader found the pooled scratch, or nothing was measured");
        assertTrue(findings.stream().anyMatch(f -> f.contains("Scratch.uses")),
                "an element load under no lock is the racy read of the slot itself and orders "
                        + "nothing. Findings were: " + findings);
    }

    @Test
    @DisplayName("an array read and written in a helper class under its caller's monitor hands over too (#1815)")
    void aHelperUnderItsCallersMonitorHandsOver() throws InterruptedException {
        MonitorGuardedHelperArrayBean pool = new MonitorGuardedHelperArrayBean();
        int[] uses = new int[1];
        List<String> findings = findings(pool::use, () -> uses[0] = pool.use());
        assertEquals(2, uses[0], "the second owner got the pooled item, or nothing was measured");
        assertFalse(findings.stream().anyMatch(f -> f.contains("Item.uses")),
                "nothing in the helper shows a lock, but its caller holds one. Findings were: " + findings);
    }

    @Test
    @DisplayName("the same helper called under no monitor keeps its finding (#1815)")
    void aHelperUnderNoMonitorOrdersNothing() throws InterruptedException {
        MonitorGuardedHelperArrayBean pool = new MonitorGuardedHelperArrayBean();
        int[] uses = new int[1];
        List<String> findings = findings(pool::use, () -> uses[0] = pool.useWithoutTheMonitor());
        assertEquals(2, uses[0], "the reader found the pooled item, or nothing was measured");
        assertTrue(findings.stream().anyMatch(f -> f.contains("Item.uses")),
                "the load is made under no lock and orders nothing. Findings were: " + findings);
    }

    /** Runs the writer to completion, then the reader, on two workers the model does not order. */
    private static List<String> findings(Runnable writer, Runnable reader) throws InterruptedException {
        AtomicityValidator validator = new AtomicityValidator();
        Set<Long> workers = ConcurrentHashMap.newKeySet();
        try (TelemetryBridge bridge = TelemetryBridge.activateWithFilter(validator, workers::contains)) {
            CountDownLatch written = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    writer.run();
                } finally {
                    written.countDown();
                    done.countDown();
                }
            }, "pool-first-owner").start();
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    assertTrue(written.await(10, TimeUnit.SECONDS), "the first owner never finished");
                    reader.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "pool-next-owner").start();
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream().toList();
    }
}
