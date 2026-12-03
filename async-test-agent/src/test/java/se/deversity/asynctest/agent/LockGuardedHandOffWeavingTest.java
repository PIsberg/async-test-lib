package se.deversity.asynctest.agent;

import com.example.agentfixture.BorrowedLockPool;
import com.example.agentfixture.LockGuardedPoolBean;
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
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An object handed over through a field or an array that is read and written under one
 * {@code java.util.concurrent} lock (#1723), end to end. The lock form of #1247 and #1596, which
 * knew only monitors. The pools of Druid and commons-pool2 work this way, in helpers that run under
 * their caller's lock.
 *
 * <p>Each broken twin differs by the one thing the edge needs and must keep its finding.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class LockGuardedHandOffWeavingTest {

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

        AsyncTestAgent.selfAttach("includes=com.example.agentfixture,collections=true,fields=true");
    }

    @AfterEach
    void stopRegistry() {
        TelemetryRegistry.stop();
    }

    private final LockGuardedPoolBean pool = new LockGuardedPoolBean();

    private static void assertOrdered(IntSupplier first, IntSupplier second) throws InterruptedException {
        int[] uses = new int[1];
        List<String> findings = findings(first::getAsInt, () -> uses[0] = second.getAsInt());
        assertEquals(2, uses[0], "the second owner got the first one's item, or nothing was measured");
        assertFalse(findings.stream().anyMatch(f -> f.contains("uses")),
                "the item was taken under the lock it was put back under: " + findings);
    }

    private static void assertReported(int expected, IntSupplier first, IntSupplier second)
            throws InterruptedException {
        int[] uses = new int[1];
        List<String> findings = findings(first::getAsInt, () -> uses[0] = second.getAsInt());
        assertEquals(expected, uses[0], "the second owner got the first one's item, or nothing was measured");
        assertTrue(findings.stream().anyMatch(f -> f.contains("uses")), "must be reported: " + findings);
    }

    @Test
    @DisplayName("a field read and written under a lock hands its object over")
    void throughAField() throws InterruptedException {
        assertOrdered(pool::useThroughTheField, pool::useThroughTheField);
    }

    @Test
    @DisplayName("an array read and written under a lock hands its objects over")
    void throughAnArray() throws InterruptedException {
        assertOrdered(pool::useThroughTheArray, pool::useThroughTheArray);
    }

    @Test
    @DisplayName("helpers that run under their caller's lock hand the object over")
    void throughHelpers() throws InterruptedException {
        assertOrdered(pool::useThroughHelpers, pool::useThroughHelpers);
    }

    @Test
    @DisplayName("a lock passed as a parameter counts as well")
    void throughALockThatIsAParameter() throws InterruptedException {
        BorrowedLockPool borrowed = new BorrowedLockPool();
        Lock lock = new ReentrantLock();
        assertOrdered(() -> borrowed.use(lock), () -> borrowed.use(lock));
    }

    @Test
    @DisplayName("an item taken under another lock keeps its finding")
    void underAnotherLock() throws InterruptedException {
        assertReported(2, pool::useThroughTheArray, pool::useTakenUnderAnotherLock);
    }

    @Test
    @DisplayName("an item taken under no lock keeps its finding")
    void underNoLock() throws InterruptedException {
        assertReported(2, pool::useThroughTheArray, pool::useTakenWithoutTheLock);
    }

    @Test
    @DisplayName("an item used after it was given back keeps its finding")
    void usedAfterItWasGivenBack() throws InterruptedException {
        assertReported(3, pool::useAfterGivingItBack, pool::useThroughHelpers);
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
            }, "handoff-writer").start();
            new Thread(() -> {
                workers.add(Thread.currentThread().threadId());
                try {
                    assertTrue(written.await(10, TimeUnit.SECONDS), "the writer never finished");
                    reader.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }, "handoff-reader").start();
            assertTrue(done.await(10, TimeUnit.SECONDS), "worker threads did not finish");
            TelemetryRegistry.flush();
        }
        return validator.analyzeAtomicity().unsafeFieldAccesses.stream().toList();
    }
}
