package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ConcurrentCloseRaceDetector} (#2162). Each step runs on a named thread
 * that is joined before the next starts, so the order the detector sees is the order written
 * here and every overlap is between two live, distinct threads. The racing pair with real
 * contention is in {@code DetectorAccuracyEvalTest}.
 */
class ConcurrentCloseRaceDetectorTest {

    private final Object resource = new Object();

    /** Runs {@code step} on a fresh thread called {@code name} and waits for it. */
    private static void on(String name, Runnable step) throws InterruptedException {
        AtomicReference<Throwable> died = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                step.run();
            } catch (Throwable e) {
                died.set(e);
            }
        }, name);
        t.start();
        t.join();
        if (died.get() != null) {
            throw new AssertionError("step on " + name + " failed", died.get());
        }
    }

    private static List<String> issues(ConcurrentCloseRaceDetector.Report report) {
        return report.structuredViolations.stream()
                .map(v -> String.valueOf(v.attributes().get("issue")))
                .toList();
    }

    @Test
    @DisplayName("nothing recorded is clean")
    void cleanWhenNothingRecorded() {
        ConcurrentCloseRaceDetector.Report report = new ConcurrentCloseRaceDetector().analyze();
        assertFalse(report.hasIssues());
        assertTrue(report.toString().contains("clean"));
    }

    @Test
    @DisplayName("two threads inside the teardown at once is a concurrent close")
    void overlappingClosesFire() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer-1", () -> d.recordCloseStart(resource));
        on("closer-2", () -> d.recordCloseStart(resource));
        on("closer-1", () -> d.recordCloseEnd(resource));
        on("closer-2", () -> d.recordCloseEnd(resource));

        var report = d.analyze();
        assertEquals(List.of("concurrentClose"), issues(report), report::toString);
        Violation v = report.structuredViolations.get(0);
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertTrue(v.message().contains("closer-1") && v.message().contains("closer-2"), v::message);
    }

    @Test
    @DisplayName("a second thread running the teardown after the first finished is a double close")
    void sequentialTeardownByAnotherThreadFires() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer-1", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        on("closer-2", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        assertEquals(List.of("doubleClose"), issues(d.analyze()));
    }

    @Test
    @DisplayName("a close that starts while another thread's operation is in flight fires")
    void closeDuringAnOperationFires() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("reader", () -> d.recordOperationStart(resource, "read"));
        on("closer", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        on("reader", () -> d.recordOperationEnd(resource));

        var report = d.analyze();
        assertEquals(List.of("useDuringClose"), issues(report), report::toString);
        assertEquals("read", report.structuredViolations.get(0).attributes().get("operation"));
    }

    @Test
    @DisplayName("an operation that starts while another thread is closing fires")
    void operationDuringACloseFires() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer", () -> d.recordCloseStart(resource));
        on("writer", () -> {
            d.recordOperationStart(resource, "write");
            d.recordOperationEnd(resource);
        });
        on("closer", () -> d.recordCloseEnd(resource));
        assertEquals(List.of("useDuringClose"), issues(d.analyze()));
    }

    @Test
    @DisplayName("an operation that starts after another thread's close returned fires")
    void operationAfterACloseFires() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        on("writer", () -> {
            d.recordOperationStart(resource, "write");
            d.recordOperationEnd(resource);
        });
        var report = d.analyze();
        assertEquals(List.of("useAfterClose"), issues(report), report::toString);
        assertTrue(report.toString().contains("Fix:"), report::toString);
    }

    @Test
    @DisplayName("operations that all end before the close, and a close gated to one thread, are clean")
    void orderedUseAndAGatedCloseAreClean() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("reader-1", () -> {
            d.recordOperationStart(resource, "read");
            d.recordOperationEnd(resource);
        });
        on("reader-2", () -> {
            d.recordOperationStart(resource, "read");
            d.recordOperationEnd(resource);
        });
        // Only the thread that won the closed flag runs the teardown; the loser records nothing.
        on("closer-1", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("a close that calls the resource's own operations on its thread is clean")
    void closeOnItsOwnThreadIsClean() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("owner", () -> {
            d.recordOperationStart(resource, "read");
            d.recordCloseStart(resource);        // a read that hits the end closes the stream
            d.recordOperationStart(resource, "flush");
            d.recordOperationEnd(resource);
            d.recordCloseEnd(resource);
            d.recordOperationEnd(resource);
            d.recordCloseStart(resource);        // and the same thread closing again is not a race
            d.recordCloseEnd(resource);
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a close in one round and a use in the next are ordered by the runner")
    void roundsDoNotPair() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        d.markInvocationStart();
        on("writer", () -> {
            d.recordOperationStart(resource, "write");
            d.recordOperationEnd(resource);
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("a finding from a closed round survives the next round start, and analyze is idempotent")
    void findingsSurviveTheirRound() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer-1", () -> d.recordCloseStart(resource));
        on("closer-2", () -> d.recordCloseStart(resource));
        d.markInvocationStart();
        on("closer-1", () -> d.recordCloseStart(resource));
        on("closer-2", () -> d.recordCloseStart(resource));
        var first = d.analyze();
        var second = d.analyze();
        assertEquals(List.of("concurrentClose"), issues(first));
        assertEquals(2, first.structuredViolations.get(0).attributes().get("count"));
        assertEquals(first.violations, second.violations);
    }

    @Test
    @DisplayName("each resource is judged on its own")
    void resourcesAreSeparate() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        Object other = new Object();
        on("closer", () -> {
            d.recordCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        on("writer", () -> {
            d.recordOperationStart(other, "write");
            d.recordOperationEnd(other);
        });
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("an end without a start, and null arguments, record nothing")
    void unbalancedAndNullAreIgnored() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("a", () -> {
            d.recordOperationEnd(resource);
            d.recordCloseEnd(resource);
            d.recordOperationStart(null, "read");
            d.recordOperationEnd(null);
            d.recordCloseStart(null);
            d.recordCloseEnd(null);
        });
        on("b", () -> {
            d.recordOperationStart(resource, null);
            d.recordOperationEnd(resource);
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    @DisplayName("past the per-round cap, operations are counted as dropped rather than kept")
    void operationsPastTheCapAreDropped() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("busy", () -> {
            for (int i = 0; i < ConcurrentCloseRaceDetector.MAX_EVENTS_PER_ROUND / 2; i++) {
                d.recordOperationStart(resource, "read");
                d.recordOperationEnd(resource);
            }
        });
        on("late", () -> d.recordOperationStart(resource, "read"));
        assertEquals(1, d.droppedEvents());
    }

    @Test
    @DisplayName("an operation whose end fell past the cap is not in flight when a later close starts (#2206 review)")
    void anEndLostAtTheCapLeavesNoOperationOpen() throws Exception {
        var d = new ConcurrentCloseRaceDetector();
        loseAnEndAtTheCapThenClose(d);
        assertFalse(d.analyze().hasIssues(), "every operation had ended before the close");
        assertEquals(4, d.droppedEvents());
    }

    @Test
    @DisplayName("an operation left open in a later round is still judged after a round that lost ends (#2206 review)")
    void aLostEndIsForgottenWithItsRound() throws Exception {
        var d = new ConcurrentCloseRaceDetector();
        for (int i = 0; i < ConcurrentCloseRaceDetector.MAX_EVENTS_PER_ROUND; i++) {
            d.recordOperationStart(resource, "length");
            d.recordOperationEnd(resource);
        }
        d.markInvocationStart();
        d.recordOperationStart(resource, "read"); // this thread, whose ends were lost last round
        on("closer", () -> d.recordIdempotentCloseStart(resource));
        assertEquals(List.of("useDuringClose"), issues(d.analyze()));
    }

    @Test
    @DisplayName("an end lost after a close hides no operation that close overlapped (#2206 review)")
    void anEndLostAfterACloseHidesNothing() throws Exception {
        var d = new ConcurrentCloseRaceDetector();
        var open = new java.util.concurrent.CountDownLatch(1);
        var closed = new java.util.concurrent.CountDownLatch(1);
        Thread reader = new Thread(() -> {
            d.recordOperationStart(resource, "read");
            open.countDown();
            try {
                closed.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            for (int i = 0; i < ConcurrentCloseRaceDetector.MAX_EVENTS_PER_ROUND; i++) {
                d.recordOperationStart(resource, "length");
                d.recordOperationEnd(resource);
            }
            d.recordOperationEnd(resource);
        }, "reader");
        reader.start();
        open.await();
        on("closer", () -> {
            d.recordIdempotentCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        closed.countDown();
        reader.join();
        assertTrue(d.droppedEvents() > 0, "the reader's own end fell past twice the cap");
        assertEquals(List.of("useDuringClose", "useAfterClose"), issues(d.analyze()));
    }

    private void loseAnEndAtTheCapThenClose(ConcurrentCloseRaceDetector d) throws InterruptedException {
        var oneOpen = new java.util.concurrent.CountDownLatch(1);
        var capReached = new java.util.concurrent.CountDownLatch(1);
        Thread reader = new Thread(() -> {
            for (int i = 0; i < ConcurrentCloseRaceDetector.MAX_EVENTS_PER_ROUND / 2 - 1; i++) {
                d.recordOperationStart(resource, "length");
                d.recordOperationEnd(resource);
            }
            d.recordOperationStart(resource, "length");
            d.recordOperationStart(resource, "read"); // nested, and the last record the cap admits
            oneOpen.countDown();
            try {
                capReached.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            d.recordOperationEnd(resource);
            d.recordOperationEnd(resource);
        }, "reader");
        reader.start();
        oneOpen.await();
        on("peer", () -> {
            d.recordOperationStart(resource, "length");
            d.recordOperationEnd(resource);
        });
        capReached.countDown();
        reader.join();
        on("closer", () -> {
            d.recordIdempotentCloseStart(resource);
            d.recordCloseEnd(resource);
        });
    }

    @Test
    @DisplayName("past the cap, a close and the use after it are still kept (#2200 review)")
    void aCloseAfterALongLoopStillPairs() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("busy", () -> {
            for (int i = 0; i < ConcurrentCloseRaceDetector.MAX_EVENTS_PER_ROUND / 2; i++) {
                d.recordOperationStart(resource, "deflate");
                d.recordOperationEnd(resource);
            }
            d.recordIdempotentCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        on("reader", () -> d.recordOperationStart(resource, "inflate"));
        assertEquals(List.of("useAfterClose"), issues(d.analyze()),
                "a compress loop of 2,048 calls fills the cap; dropping the end() would hide the race");
        assertEquals(0, d.droppedEvents());
    }

    @Test
    @DisplayName("after a close, records past twice the cap are dropped")
    void aClosedRoundIsStillBounded() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("busy", () -> {
            d.recordIdempotentCloseStart(resource);
            d.recordCloseEnd(resource);
            for (int i = 0; i < ConcurrentCloseRaceDetector.MAX_EVENTS_PER_ROUND; i++) {
                d.recordOperationStart(resource, "read");
                d.recordOperationEnd(resource);
            }
        });
        assertEquals(2, d.droppedEvents());
    }

    @Test
    @DisplayName("idempotent closes on two threads, overlapping or not, are silent (#2180)")
    void idempotentClosesNeverPairWithEachOther() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer-1", () -> d.recordIdempotentCloseStart(resource));
        on("closer-2", () -> d.recordIdempotentCloseStart(resource));
        on("closer-3", () -> {
            d.recordIdempotentCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        assertFalse(d.analyze().hasIssues(), "a close the resource makes idempotent tears down once");
    }

    @Test
    @DisplayName("an operation after another thread's idempotent close is a use after close (#2180)")
    void idempotentCloseStillJudgesOperations() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer", () -> {
            d.recordIdempotentCloseStart(resource);
            d.recordCloseEnd(resource);
        });
        on("reader", () -> d.recordOperationStart(resource, "getEntry"));
        assertEquals(List.of("useAfterClose"), issues(d.analyze()));
    }

    @Test
    @DisplayName("an idempotent close during another thread's operation is a use during close (#2180)")
    void idempotentCloseDuringAnOperationFires() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("reader", () -> d.recordOperationStart(resource, "getInputStream"));
        on("closer", () -> d.recordIdempotentCloseStart(resource));
        assertEquals(List.of("useDuringClose"), issues(d.analyze()));
    }

    @Test
    @DisplayName("a ZipFile's findings are graded OBSERVED, a recorded resource's ASSERTED (#2180)")
    void gradesNameThePathTheSpansCameFrom() throws Exception {
        var d = new ConcurrentCloseRaceDetector();
        java.nio.file.Path file = java.nio.file.Files.createTempFile("ccr", ".zip");
        try {
            try (var out = new java.util.zip.ZipOutputStream(java.nio.file.Files.newOutputStream(file))) {
                out.putNextEntry(new java.util.zip.ZipEntry("a"));
                out.closeEntry();
            }
            try (var zip = new java.util.zip.ZipFile(file.toFile())) {
                on("closer", () -> {
                    d.recordIdempotentCloseStart(zip);
                    d.recordCloseEnd(zip);
                    d.recordCloseStart(resource);
                    d.recordCloseEnd(resource);
                });
                on("reader", () -> {
                    d.recordOperationStart(zip, "getEntry");
                    d.recordOperationStart(resource, "read");
                });
                var grades = d.analyze().grades();
                assertEquals(2, grades.size());
                assertEquals(java.util.Set.of(DetectorTrust.Evidence.OBSERVED, DetectorTrust.Evidence.ASSERTED),
                        grades.stream().map(GradedFindings.Grade::evidence).collect(java.util.stream.Collectors.toSet()));
                assertTrue(grades.stream().allMatch(g -> g.tier() == TrustTier.FACT
                        && g.severity() == IssueSeverity.HIGH));
            }
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    @Test
    @DisplayName("an Inflater's and a Deflater's findings are graded OBSERVED, as the agent brackets them (#2200)")
    void zlibStreamsAreGradedAsWoven() throws Exception {
        var d = new ConcurrentCloseRaceDetector();
        var inflater = new java.util.zip.Inflater();
        var deflater = new java.util.zip.Deflater();
        try {
            on("closer", () -> {
                d.recordIdempotentCloseStart(inflater);
                d.recordCloseEnd(inflater);
                d.recordIdempotentCloseStart(deflater);
                d.recordCloseEnd(deflater);
            });
            on("user", () -> {
                d.recordOperationStart(inflater, "setInput");
                d.recordOperationStart(deflater, "deflate");
            });
            var grades = d.analyze().grades();
            assertEquals(2, grades.size());
            assertTrue(grades.stream().allMatch(g -> g.evidence() == DetectorTrust.Evidence.OBSERVED),
                    "both are bracketed by the agent's own hooks: " + grades);
        } finally {
            inflater.end();
            deflater.end();
        }
    }

    @Test
    @DisplayName("reset forgets every resource")
    void resetClears() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        on("closer-1", () -> d.recordCloseStart(resource));
        on("closer-2", () -> d.recordCloseStart(resource));
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    @DisplayName("a recorded resource is not kept alive by the detector")
    void resourceIsNotRetained() throws InterruptedException {
        var d = new ConcurrentCloseRaceDetector();
        AbstractInstanceDetectorTest.assertNotRetained(r -> {
            d.recordOperationStart(r, "read");
            d.recordOperationEnd(r);
        });
    }
}
