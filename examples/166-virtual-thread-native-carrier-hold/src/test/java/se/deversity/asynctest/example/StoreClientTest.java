package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.VirtualThreadNativeCarrierHoldDetector;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for StoreClient.
 *
 * ========================================================================
 * DETECTOR: VirtualThreadNativeCarrierHoldDetector
 *           (DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD)
 * ========================================================================
 *
 * A virtual thread that blocks in Java parks and frees its carrier. One that
 * blocks inside native code does not: the carrier is held for the whole call,
 * and JFR's jdk.VirtualThreadPinned never fires because nothing parked.
 *
 * THE BUG:
 *   - StoreClient.getDirect, called from virtual threads
 *
 * THE FIX:
 *   - StoreClient.get: a platform pool makes the call, the virtual thread parks
 *
 * The NativeStore here sleeps 30 ms inside the recorded span; that stands for
 * the binding waiting in the kernel, which a test cannot do portably.
 */
class StoreClientTest {

    private static final byte[] VALUE = {1, 2, 3};

    /** Stands for a native binding whose call blocks for 30 ms. */
    private static final StoreClient.NativeStore BLOCKING = key -> {
        try {
            Thread.sleep(30);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return VALUE;
    };

    private static StoreClient.Probe recording(VirtualThreadNativeCarrierHoldDetector d) {
        return new StoreClient.Probe() {
            @Override
            public void enter(String call) {
                d.recordNativeEnter(call);
            }

            @Override
            public void exit(String call) {
                d.recordNativeExit(call);
            }
        };
    }

    /** Runs {@code reads} reads on as many virtual threads, released together. */
    private static void readOnVirtualThreads(int reads, Runnable read) throws InterruptedException {
        CountDownLatch go = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < reads; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                read.run();
            }));
        }
        go.countDown();
        for (Thread t : threads) {
            t.join();
        }
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. A virtual thread reads directly and holds its carrier.
    // -----------------------------------------------------------------------

    @Test
    void getDirect_holdsTheCarrier() throws InterruptedException {
        var detector = new VirtualThreadNativeCarrierHoldDetector();
        try (var client = new StoreClient(BLOCKING, recording(detector), 2)) {
            readOnVirtualThreads(1, () -> assertArrayEquals(VALUE, client.getDirect("k")));
        }

        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("longNativeHold", v.attributes().get("issue"));
        assertEquals(IssueSeverity.MEDIUM, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. A platform pool thread makes the call; nothing is held.
    // -----------------------------------------------------------------------

    @Test
    void get_offloadsTheNativeCall() throws InterruptedException {
        var detector = new VirtualThreadNativeCarrierHoldDetector();
        try (var client = new StoreClient(BLOCKING, recording(detector), 2)) {
            readOnVirtualThreads(4, () -> assertArrayEquals(VALUE, client.get("k")));
        }

        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: twice as many direct readers as carriers hold every carrier.
    // -----------------------------------------------------------------------

    @Test
    void getDirect_fromManyVirtualThreadsExhaustsTheCarriers() throws InterruptedException {
        var detector = new VirtualThreadNativeCarrierHoldDetector();
        int carriers = Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
                Runtime.getRuntime().availableProcessors());
        try (var client = new StoreClient(BLOCKING, recording(detector), 2)) {
            readOnVirtualThreads(2 * carriers, () -> client.getDirect("k"));
        }

        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream().anyMatch(v ->
                "nativeCarrierExhaustion".equals(v.attributes().get("issue"))
                        && v.severity() == IssueSeverity.HIGH), report::toString);
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Each worker reads on a virtual thread, every
    // round; failOn = MEDIUM fails the test on a finding, so switching
    // readFor() to getDirect turns it red.
    // -----------------------------------------------------------------------

    private static byte[] readFor(StoreClient client) {
        return client.get("k");
    }

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 60_000,
               includes = {DetectorType.VIRTUAL_THREAD_NATIVE_CARRIER_HOLD}, failOn = FailOn.MEDIUM)
    void readsUnderTheRunner() throws InterruptedException {
        var detector = AsyncTestContext.virtualThreadNativeCarrierHoldDetector();
        try (var client = new StoreClient(BLOCKING, recording(detector), 1)) {
            readOnVirtualThreads(1, () -> assertArrayEquals(VALUE, readFor(client)));
        }
    }
}
