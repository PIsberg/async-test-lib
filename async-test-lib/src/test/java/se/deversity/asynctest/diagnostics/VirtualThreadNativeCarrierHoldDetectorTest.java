package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The span between {@code recordNativeEnter} and {@code recordNativeExit} stands for the native
 * call; a sleep inside it stands for the call blocking in the kernel.
 */
class VirtualThreadNativeCarrierHoldDetectorTest {

    /** Runs {@code body} on a new virtual thread and waits for it. */
    private static void onVirtualThread(Runnable body) throws InterruptedException {
        Thread.ofVirtual().start(body).join();
    }

    private static void hold(VirtualThreadNativeCarrierHoldDetector d, String call, long millis) {
        d.recordNativeEnter(call);
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            d.recordNativeExit(call);
        }
    }

    private static Violation only(VirtualThreadNativeCarrierHoldDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0);
    }

    @Test
    @DisplayName("a native call holding a virtual thread's carrier 10 ms or more is MEDIUM")
    void longHoldOnAVirtualThreadIsMedium() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        onVirtualThread(() -> hold(d, "sqlite3_step", 15));

        Violation v = only(d);
        assertEquals(IssueSeverity.MEDIUM, v.severity());
        assertEquals("longNativeHold", v.attributes().get("issue"));
        assertEquals("sqlite3_step", v.attributes().get("call"));
        assertEquals(1, v.attributes().get("count"));
        assertTrue(((Number) v.attributes().get("longestMillis")).longValue() >= 10, v.message());
    }

    @Test
    @DisplayName("a fast native call on a virtual thread is silent")
    void shortHoldIsSilent() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        onVirtualThread(() -> hold(d, "crc32", 0));

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a long native call on a platform thread is silent: that is the fix")
    void platformThreadIsIgnored() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(1);
        Thread t = Thread.ofPlatform().start(() -> hold(d, "sqlite3_step", 15));
        t.join();

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("as many virtual threads inside native calls at once as there are carriers is HIGH")
    void carriersAllInsideNativeIsHigh() throws InterruptedException {
        int carriers = 3;
        var d = new VirtualThreadNativeCarrierHoldDetector(carriers);
        CountDownLatch inside = new CountDownLatch(carriers);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < carriers; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                d.recordNativeEnter("rocksdb_get");
                inside.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    d.recordNativeExit("rocksdb_get");
                }
            }));
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        Thread.sleep(15);                                     // every carrier held past the threshold
        release.countDown();
        for (Thread t : threads) {
            t.join();
        }

        var report = d.analyze();
        assertTrue(report.structuredViolations.stream().anyMatch(v ->
                        "nativeCarrierExhaustion".equals(v.attributes().get("issue"))
                                && v.severity() == IssueSeverity.HIGH
                                && Integer.valueOf(carriers).equals(v.attributes().get("peak"))),
                report::toString);
    }

    @Test
    @DisplayName("fast native calls filling every carrier for an instant are silent: nothing was held")
    void fastCallsFillingEveryCarrierAreSilent() throws InterruptedException {
        int carriers = 3;
        var d = new VirtualThreadNativeCarrierHoldDetector(carriers);
        CountDownLatch inside = new CountDownLatch(carriers);
        CountDownLatch release = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < carriers; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                d.recordNativeEnter("crc32");
                inside.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    d.recordNativeExit("crc32");
                }
            }));
        }
        assertTrue(inside.await(5, TimeUnit.SECONDS));
        release.countDown();
        for (Thread t : threads) {
            t.join();
        }

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("fewer virtual threads inside native calls than carriers, each fast, is silent")
    void belowTheCarrierCountIsSilent() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(8);
        for (int i = 0; i < 3; i++) {
            onVirtualThread(() -> hold(d, "rocksdb_get", 0));
        }

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("a long hold in the first round only, as a library load, is silent in a multi-round run")
    void firstRoundWarmUpIsSilent() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        d.markInvocationStart();
        onVirtualThread(() -> hold(d, "dlopen", 15));
        d.markInvocationStart();
        onVirtualThread(() -> hold(d, "dlopen", 0));

        assertFalse(d.analyze().hasIssues(), d.analyze()::toString);
    }

    @Test
    @DisplayName("long holds in two rounds are reported")
    void longHoldsInTwoRoundsFire() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        d.markInvocationStart();
        onVirtualThread(() -> hold(d, "fsync", 12));
        d.markInvocationStart();
        onVirtualThread(() -> hold(d, "fsync", 12));

        Violation v = only(d);
        assertEquals(2, v.attributes().get("count"));
        assertEquals(2, v.attributes().get("rounds"));
    }

    @Test
    @DisplayName("an exit with no enter, and a null call name, are tolerated")
    void toleratesBadInput() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        onVirtualThread(() -> d.recordNativeExit("never-entered"));
        onVirtualThread(() -> hold(d, null, 12));

        assertEquals("native call", only(d).attributes().get("call"));
    }

    @Test
    @DisplayName("reset forgets every hold and the peak")
    void resetClears() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        onVirtualThread(() -> hold(d, "fsync", 12));

        d.reset();

        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void twoLongHoldsReturningTogetherStillCountAsExhaustion() throws Exception {
        for (int attempt = 0; attempt < 40; attempt++) {
            VirtualThreadNativeCarrierHoldDetector detector = new VirtualThreadNativeCarrierHoldDetector(2);
            java.util.concurrent.CyclicBarrier inside = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.CyclicBarrier leaving = new java.util.concurrent.CyclicBarrier(2);
            Runnable call = () -> {
                try {
                    detector.recordNativeEnter("rocksdb_get");
                    inside.await(5, java.util.concurrent.TimeUnit.SECONDS);
                    Thread.sleep(12);
                    leaving.await(5, java.util.concurrent.TimeUnit.SECONDS); // both return at once
                    detector.recordNativeExit("rocksdb_get");
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            };
            Thread a = Thread.ofVirtual().start(call);
            Thread b = Thread.ofVirtual().start(call);
            a.join();
            b.join();
            assertTrue(detector.analyze().structuredViolations.stream()
                            .anyMatch(v -> "nativeCarrierExhaustion".equals(v.attributes().get("issue"))),
                    "attempt " + attempt + ": both carriers were held, and both calls returned at the same "
                            + "moment; each must still see the other: " + detector.analyze());
        }
    }

    /** One hold of exactly {@code millis} on {@code clock}, whatever the machine's load does to a spin. */
    private static void clockedHold(VirtualThreadNativeCarrierHoldDetector d, java.util.concurrent.atomic.AtomicLong clock,
                                    String call, long millis) {
        d.recordNativeEnter(call);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
        d.recordNativeExit(call);
    }

    @Test
    @DisplayName("repeated multi-millisecond holds are a LOW finding graded ADVISORY")
    void repeatedShortHoldsAreAdvisory() throws InterruptedException {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var d = new VirtualThreadNativeCarrierHoldDetector(64, clock::get);
        onVirtualThread(() -> {
            for (int i = 0; i < VirtualThreadNativeCarrierHoldDetector.ADVISORY_MIN_CALLS; i++) {
                clockedHold(d, clock, "crc_update", 4);
            }
        });

        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        Violation v = report.structuredViolations.get(0);
        assertEquals(IssueSeverity.LOW, v.severity());
        assertEquals("repeatedNativeHolds", v.attributes().get("issue"));
        assertEquals("crc_update", v.attributes().get("call"));
        assertEquals(List.of(new GradedFindings.Grade(IssueSeverity.LOW, TrustTier.ADVISORY,
                "repeated native holds in crc_update", DetectorTrust.Evidence.OBSERVED)), report.grades());
    }

    @Test
    @DisplayName("short holds fewer than the advisory count stay silent")
    void fewShortHoldsAreSilent() throws InterruptedException {
        var clock = new java.util.concurrent.atomic.AtomicLong();
        var d = new VirtualThreadNativeCarrierHoldDetector(64, clock::get);
        onVirtualThread(() -> {
            for (int i = 0; i < VirtualThreadNativeCarrierHoldDetector.ADVISORY_MIN_CALLS - 1; i++) {
                clockedHold(d, clock, "crc_update", 4);
            }
        });

        var report = d.analyze();
        assertFalse(report.hasIssues(), report::toString);
        assertTrue(report.grades().isEmpty());
    }

    @Test
    @DisplayName("a long hold is graded FACT, so a FACT gate still acts on it")
    void longHoldIsGradedFact() throws InterruptedException {
        var d = new VirtualThreadNativeCarrierHoldDetector(64);
        onVirtualThread(() -> hold(d, "sqlite3_step", 15));

        assertEquals(List.of(new GradedFindings.Grade(IssueSeverity.MEDIUM, TrustTier.FACT,
                "long native hold in sqlite3_step", DetectorTrust.Evidence.OBSERVED)), d.analyze().grades());
    }
}
