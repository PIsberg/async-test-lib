package se.deversity.asynctest.agent;

import com.example.agentfixture.BusyLockGuardedPoolBean;
import com.example.agentfixture.ListenerPromiseBean;
import com.example.agentfixture.LockGuardedCollectionPoolBean;
import com.example.agentfixture.MonitorGuardedHelperPoolBean;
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
import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * An object handed over through a plain list or map that is used only under one lock (#1752), end
 * to end: the collection form of #1723's field and array hand-off. Each broken twin differs by the
 * one thing the edge needs and must keep its finding.
 *
 * <p>Own class: {@code selfAttach} is at most once per JVM and this needs {@code fields=true}.
 */
@Tag("e2e")
class LockGuardedCollectionHandOffWeavingTest {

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

    private final LockGuardedCollectionPoolBean pool = new LockGuardedCollectionPoolBean();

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
    @DisplayName("an ArrayList used under a lock hands its object over: remove(int) and add(int, E)")
    void throughAList() throws InterruptedException {
        assertOrdered(pool::useFromTheList, pool::useFromTheList);
    }

    @Test
    @DisplayName("the same under the list's own monitor: remove(int) and add(E)")
    void throughAListUnderItsMonitor() throws InterruptedException {
        assertOrdered(pool::useFromTheListUnderItsMonitor, pool::useFromTheListUnderItsMonitor);
    }

    @Test
    @DisplayName("a LinkedList walked and emptied by its iterator under a lock hands its object over")
    void throughAnIterator() throws InterruptedException {
        assertOrdered(pool::useThroughTheIterator, pool::useThroughTheIterator);
    }

    @Test
    @DisplayName("taken by the iterator and put back with addFirst, as HttpClient 4's pool does")
    void throughAnIteratorAndAddFirst() throws InterruptedException {
        assertOrdered(pool::useLikeHttpClient4, pool::useLikeHttpClient4);
    }

    @Test
    @DisplayName("an object read in place with get under the lock it was stored under is ordered")
    void inPlace() throws InterruptedException {
        assertOrdered(pool::useInPlace, pool::useInPlace);
    }

    @Test
    @DisplayName("a HashMap used under a lock hands its object over: remove and put")
    void throughAMap() throws InterruptedException {
        assertOrdered(pool::useFromTheMap, pool::useFromTheMap);
    }

    @Test
    @DisplayName("a HashMap walked by its values() and filled by computeIfAbsent, both under a lock, hands its object over")
    void throughTheValuesOfAMap() throws InterruptedException {
        assertOrdered(pool::useFromTheValuesOfTheMap, pool::useFromTheValuesOfTheMap);
    }

    @Test
    @DisplayName("a batch drained out of a list and put back into it with addAll under a lock is handed over")
    void throughABatch() throws InterruptedException {
        assertOrdered(pool::useTheDrainedBatch, pool::useTheDrainedBatch);
    }

    @Test
    @DisplayName("the value a put into a ConcurrentHashMap replaced is ordered after the put that stored it")
    void throughAPutThatReplacesIt() throws InterruptedException {
        assertOrdered(pool::useTheOneThatPutReplaced, pool::useTheOneThatPutReplaced);
    }

    @Test
    @DisplayName("an object taken out of a map's values() under no lock keeps its finding")
    void valuesUnderNoLock() throws InterruptedException {
        assertReported(2, pool::useFromTheValuesOfTheMap, pool::useFromTheValuesWithoutTheLock);
    }

    @Test
    @DisplayName("a pool of 16 in an array: an object put back 16 put-backs ago is still handed over")
    void throughABusyArray() throws InterruptedException {
        BusyLockGuardedPoolBean busy = new BusyLockGuardedPoolBean();
        assertOrdered(busy::useTheWholeArray, busy::useFromTheArray);
    }

    @Test
    @DisplayName("a pool of 16 in a list: an object put back 16 put-backs ago is still handed over")
    void throughABusyList() throws InterruptedException {
        BusyLockGuardedPoolBean busy = new BusyLockGuardedPoolBean();
        assertOrdered(busy::useTheWholeList, busy::useFromTheList);
    }

    @Test
    @DisplayName("a pool of 16 that also puts each object into a second list: the take still matches")
    void throughABusyListKeptInTwoContainers() throws InterruptedException {
        BusyLockGuardedPoolBean busy = new BusyLockGuardedPoolBean();
        assertOrdered(busy::useTheWholeListAndRecordIt, busy::useFromTheListAndRecordIt);
    }

    @Test
    @DisplayName("from a pool of 16, an object taken under another lock keeps its finding")
    void busyUnderAnotherLock() throws InterruptedException {
        BusyLockGuardedPoolBean busy = new BusyLockGuardedPoolBean();
        assertReported(2, busy::useTheWholeList, busy::useTakenUnderAnotherLock);
    }

    @Test
    @DisplayName("from a pool of 16, an object taken under no lock keeps its finding")
    void busyUnderNoLock() throws InterruptedException {
        BusyLockGuardedPoolBean busy = new BusyLockGuardedPoolBean();
        assertReported(2, busy::useTheWholeList, busy::useTakenWithoutTheLock);
    }

    @Test
    @DisplayName("a helper of another class that takes the object under its caller's monitor is ordered")
    void throughAHelperUnderTheCallersMonitor() throws InterruptedException {
        MonitorGuardedHelperPoolBean helped = new MonitorGuardedHelperPoolBean();
        assertOrdered(helped::use, helped::use);
    }

    @Test
    @DisplayName("the same helper called under no monitor keeps its finding")
    void throughAHelperUnderNoMonitor() throws InterruptedException {
        MonitorGuardedHelperPoolBean helped = new MonitorGuardedHelperPoolBean();
        assertReported(2, helped::use, helped::useWithoutTheMonitor);
    }

    @Test
    @DisplayName("an object taken under another lock keeps its finding")
    void underAnotherLock() throws InterruptedException {
        assertReported(2, pool::useFromTheList, pool::useTakenUnderAnotherLock);
    }

    @Test
    @DisplayName("an object taken under no lock keeps its finding")
    void underNoLock() throws InterruptedException {
        assertReported(2, pool::useFromTheList, pool::useTakenWithoutTheLock);
    }

    @Test
    @DisplayName("an object used after it was given back keeps its finding")
    void usedAfterItWasGivenBack() throws InterruptedException {
        assertReported(3, pool::useAfterGivingItBack, pool::useFromTheList);
    }

    /**
     * Adds three listeners on one worker, then notifies on another, and returns the findings about
     * the listener list (#1814).
     */
    private static List<String> listenerFindings(boolean addAfterTheLock, boolean take)
            throws InterruptedException {
        ListenerPromiseBean promise = new ListenerPromiseBean();
        int[] notified = new int[1];
        List<String> findings = findings(() -> {
            for (int i = 0; i < 3; i++) {
                Object listener = "listener-" + i;
                if (addAfterTheLock) {
                    promise.addAfterTheLock(listener);
                } else {
                    promise.addListener(listener);
                }
            }
        }, () -> notified[0] = take ? promise.notifyListeners() : promise.notifyWithoutTaking());
        assertEquals(3, notified[0], "the notifier saw every listener, or nothing was measured");
        return findings.stream().filter(f -> f.contains("Listeners.")).toList();
    }

    @Test
    @DisplayName("a list changed under a monitor, then taken out of its field under it, is ordered (Netty)")
    void listenersTakenUnderTheMonitor() throws InterruptedException {
        List<String> findings = listenerFindings(false, true);
        assertTrue(findings.isEmpty(), "every add found the list in the field before the take emptied it: "
                + findings);
    }

    @Test
    @DisplayName("a list read while it is still in its field keeps its finding")
    void listenersReadWithoutTakingThem() throws InterruptedException {
        assertFalse(listenerFindings(false, false).isEmpty(),
                "a later add can still find the list and change it while it is read");
    }

    @Test
    @DisplayName("a list added to after the monitor was let go keeps its finding")
    void listenersAddedToAfterTheMonitor() throws InterruptedException {
        assertFalse(listenerFindings(true, true).isEmpty(),
                "the adds after the monitor are not ordered before the take");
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
