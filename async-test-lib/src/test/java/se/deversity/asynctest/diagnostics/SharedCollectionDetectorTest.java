package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import se.deversity.asynctest.IsolatedJvm;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for {@link SharedCollectionDetector}.
 */
@IsolatedJvm("measures allocation or used heap, which the classes that ran before it change")
public class SharedCollectionDetectorTest {

    @Test
    void testSingleThreadReadNoIssues() {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();

        detector.registerCollection(list, "safe-list", "ArrayList");
        detector.recordRead(list, "safe-list", "get");

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();

        assertNotNull(report);
        assertFalse(report.hasIssues(), "Single-thread read should not report issues");
    }

    @Test
    void testConcurrentWriteDetection() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();

        detector.registerCollection(list, "shared-list", "ArrayList");

        Thread t1 = new Thread(() -> {
            for (int i = 0; i < 5; i++) {
                detector.recordWrite(list, "shared-list", "add");
            }
        });

        Thread t2 = new Thread(() -> {
            for (int i = 0; i < 5; i++) {
                detector.recordWrite(list, "shared-list", "add");
            }
        });

        t1.start(); t2.start();
        t1.join();  t2.join();

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();

        assertNotNull(report);
        assertTrue(report.hasIssues(), "Concurrent writes should be detected");
        assertFalse(report.concurrentWriteViolations.isEmpty(), "Should report write violations");
        assertTrue(report.concurrentWriteViolations.get(0).contains("own monitor count as guarded"));
    }

    @Test
    void testMixedReadWriteFromMultipleThreads() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        HashMap<String, String> map = new HashMap<>();

        detector.registerCollection(map, "shared-map", "HashMap");

        // One writer thread
        Thread writer = new Thread(() -> detector.recordWrite(map, "shared-map", "put"));

        // Multiple reader threads
        Thread r1 = new Thread(() -> detector.recordRead(map, "shared-map", "get"));
        Thread r2 = new Thread(() -> detector.recordRead(map, "shared-map", "get"));
        Thread r3 = new Thread(() -> detector.recordRead(map, "shared-map", "get"));

        writer.start(); writer.join();
        r1.start(); r2.start(); r3.start();
        r1.join(); r2.join(); r3.join();

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();

        assertNotNull(report);
        assertTrue(report.hasIssues(), "Mixed read-write with multiple readers should be detected");
    }

    @Test
    void aFindingSaysWhereTheCollectionWasUsed() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();

        onAThread(() -> writeFromOnePlace(detector, list));
        onAThread(() -> writeFromOnePlace(detector, list));
        onAThread(() -> readFromAnotherPlace(detector, list));

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        String text = report.toString();
        assertTrue(text.contains("accessed at: write SharedCollectionDetectorTest.writeFromOnePlace(SharedCollectionDetectorTest.java:"),
                "#1721: without a location nobody can tell which ArrayList this is; was:\n" + text);
        assertTrue(text.contains("; read SharedCollectionDetectorTest.readFromAnotherPlace(SharedCollectionDetectorTest.java:"),
                "the other thread's access is the other half of the race; was:\n" + text);
        assertEquals(List.of("writeFromOnePlace", "readFromAnotherPlace"),
                report.structuredViolations.get(0).sites().stream().map(SiteCapture.Site::methodName).toList(),
                "SARIF and IDE output read the sites from the violation");
        assertFalse(report.concurrentWriteViolations.get(0).contains("accessed at"),
                "the finding's own line must not change, or every recorded baseline stops matching");
    }

    @Test
    void aGuardedCollectionCapturesNoLocation() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            onAThread(() -> {
                synchronized (list) {
                    writeFromOnePlace(detector, list);
                }
            });
        }
        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        assertFalse(report.hasIssues());
        assertFalse(report.toString().contains("accessed at"), "nothing to locate:\n" + report);
    }

    private static void writeFromOnePlace(SharedCollectionDetector detector, List<String> list) {
        detector.recordWrite(list, "list", "add");
    }

    private static void readFromAnotherPlace(SharedCollectionDetector detector, List<String> list) {
        detector.recordRead(list, "list", "get");
    }

    private static void onAThread(Runnable body) throws InterruptedException {
        Thread thread = new Thread(body);
        thread.start();
        thread.join();
    }

    @Test
    void testAutoRegistrationOnFirstAccess() {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();

        // Write without prior registration
        detector.recordWrite(list, "auto-list", "add");

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        assertNotNull(report);
        assertTrue(report.collectionActivity.containsKey("auto-list"), "Should auto-register on first access");
    }

    @Test
    void testNullSafety() {
        SharedCollectionDetector detector = new SharedCollectionDetector();

        assertDoesNotThrow(() -> {
            detector.registerCollection(null, "null-col", "ArrayList");
            detector.recordRead(null, "null", "get");
            detector.recordWrite(null, "null", "add");
        });

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        assertNotNull(report);
    }

    @Test
    void testReportToString() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();

        detector.registerCollection(list, "report-list", "ArrayList");

        Thread t1 = new Thread(() -> detector.recordWrite(list, "report-list", "add"));
        Thread t2 = new Thread(() -> detector.recordWrite(list, "report-list", "add"));

        t1.start(); t2.start();
        t1.join();  t2.join();

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        String text = report.toString();

        assertNotNull(text);
        assertTrue(text.contains("SHARED COLLECTION ISSUES DETECTED"), "Should contain header");
        assertTrue(text.contains("Concurrent Write Violations"), "Should describe violation type");
        assertTrue(text.contains("ConcurrentHashMap"), "Should suggest fix");
    }

    @Test
    void testMultipleCollectionsTrackedIndependently() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> sharedList = new ArrayList<>();
        List<String> safeList   = new ArrayList<>();

        detector.registerCollection(sharedList, "shared", "ArrayList");
        detector.registerCollection(safeList, "safe", "ArrayList");

        Thread t1 = new Thread(() -> detector.recordWrite(sharedList, "shared", "add"));
        Thread t2 = new Thread(() -> detector.recordWrite(sharedList, "shared", "add"));
        t1.start(); t2.start();
        t1.join();  t2.join();

        // safeList used by one thread only
        detector.recordWrite(safeList, "safe", "add");

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        assertTrue(report.hasIssues(), "shared list should trigger issues");

        boolean safeListFlagged = report.concurrentWriteViolations.stream()
                .anyMatch(s -> s.contains("safe"));
        assertFalse(safeListFlagged, "safe list should not be flagged");
    }

    @Test
    void oneWriterPerRoundIsSequentialNotConcurrent() throws InterruptedException {
        // The harness orders rounds, so a collection written by one thread in each of three
        // rounds was written sequentially. Counting thread ids across the run made that three
        // writers and a race, and with virtual threads (one per task) every round brought new ids.
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<Object> list = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            detector.markInvocationStart();
            Thread writer = new Thread(() -> detector.recordWrite(list, "round-list", "add"));
            writer.start();
            writer.join();
        }

        assertFalse(detector.analyze().hasIssues(),
                "one writer per round never had two writers in flight, so nothing raced");
    }

    @Test
    void findingReportsTheWidestRoundNotTheAccumulatedIds() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<Object> list = new ArrayList<>();
        for (int round = 0; round < 3; round++) {
            detector.markInvocationStart();
            Thread first = new Thread(() -> detector.recordWrite(list, "round-list", "add"));
            Thread second = new Thread(() -> detector.recordWrite(list, "round-list", "add"));
            first.start();
            second.start();
            first.join();
            second.join();
        }

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        assertTrue(report.hasIssues(), "two writers in the same round is the race this detector exists for");
        assertTrue(report.concurrentWriteViolations.get(0).contains("from 2 threads (writes: 6)"),
                "the finding names the widest round, two threads, not the six ids the run saw: "
                        + report.concurrentWriteViolations.get(0));
    }

    @Test
    void readersAndWritersAreCountedWithinARound() throws InterruptedException {
        // One writer and two readers in the same round is the visibility shape; the same three
        // threads spread over three rounds are not.
        SharedCollectionDetector sameRound = new SharedCollectionDetector();
        HashMap<Object, Object> map = new HashMap<>();
        sameRound.markInvocationStart();
        Thread writer = new Thread(() -> sameRound.recordWrite(map, "round-map", "put"));
        Thread reader1 = new Thread(() -> sameRound.recordRead(map, "round-map", "get"));
        Thread reader2 = new Thread(() -> sameRound.recordRead(map, "round-map", "get"));
        writer.start();
        reader1.start();
        reader2.start();
        writer.join();
        reader1.join();
        reader2.join();
        assertTrue(sameRound.analyze().hasIssues(), "one writer and two readers in one round");

        SharedCollectionDetector spread = new SharedCollectionDetector();
        spread.markInvocationStart();
        Thread w = new Thread(() -> spread.recordWrite(map, "round-map", "put"));
        w.start();
        w.join();
        spread.markInvocationStart();
        Thread r1 = new Thread(() -> spread.recordRead(map, "round-map", "get"));
        r1.start();
        r1.join();
        spread.markInvocationStart();
        Thread r2 = new Thread(() -> spread.recordRead(map, "round-map", "get"));
        r2.start();
        r2.join();
        assertFalse(spread.analyze().hasIssues(), "the same accesses in three ordered rounds never overlapped");
    }

    // #1052: one writer and one other reader in a round is the concurrent-modification race (one
    // thread iterates while another adds), and it went unreported because the rule asked for two
    // readers. The writer reading its own collection is still not a second party.
    @Test
    void oneWriterBesideOneOtherReaderInARoundIsReported() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<Object> list = new ArrayList<>();
        detector.markInvocationStart();
        Thread writer = new Thread(() -> detector.recordWrite(list, "iterated-list", "add"));
        Thread reader = new Thread(() -> detector.recordRead(list, "iterated-list", "iterator"));
        writer.start();
        reader.start();
        writer.join();
        reader.join();
        assertTrue(detector.analyze().hasIssues(),
                "a writer and another thread reading the same ArrayList in one round, unguarded");
    }

    @Test
    void aWriterReadingItsOwnCollectionIsNotASecondParty() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<Object> list = new ArrayList<>();
        detector.markInvocationStart();
        Thread alone = new Thread(() -> {
            detector.recordWrite(list, "own-list", "add");
            detector.recordRead(list, "own-list", "iterator");
        });
        alone.start();
        alone.join();
        assertFalse(detector.analyze().hasIssues(), "one thread writing and reading its own list races nobody");
    }

    // #787: the round verdict did not tell reads from writes. Two unguarded readers in one round
    // latched it, so two writers in a later round were reported although every write held the
    // list's monitor and nothing ever wrote while the unguarded readers ran.
    @Test
    void unguardedReadersInOneRoundDoNotConvictGuardedWritersInAnother() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<Object> list = new ArrayList<>();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable read = () -> detector.recordRead(list, "list", "get");
        Runnable guardedWrite = () -> {
            synchronized (list) {
                detector.recordWrite(list, "list", "add");
            }
        };

        round(detector, scope, read, read);
        round(detector, scope, guardedWrite, guardedWrite);

        assertFalse(detector.analyze().hasIssues(),
                "round one only read, and every write in round two held synchronized (list): "
                        + detector.analyze().concurrentWriteViolations);
    }

    @Test
    void aWriterBesideUnguardedReadersInOneRoundIsReportedAfterAReadOnlyRound() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<Object> list = new ArrayList<>();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable read = () -> detector.recordRead(list, "list", "get");
        Runnable guardedWrite = () -> {
            synchronized (list) {
                detector.recordWrite(list, "list", "add");
            }
        };

        round(detector, scope, read, read);
        round(detector, scope, guardedWrite, read, read);

        assertTrue(detector.analyze().hasIssues(),
                "round two's readers held no lock while another thread wrote");
        assertEquals(1, detector.analyze().mixedAccessViolations.size());
    }

    // #1609: OGNL's HashMapCache reads its HashMap with no lock, then writes it under
    // synchronized (cache). Every write held the lock, so the finding is the readers' visibility,
    // not "write operations from N threads - DATA CORRUPTION RISK".
    @Test
    void guardedWritersBesideUnguardedReadersAreAVisibilityRisk() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        java.util.Map<Object, Object> cache = new java.util.HashMap<>();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable lookUpThenFill = () -> {
            detector.recordRead(cache, "cache", "get");
            synchronized (cache) {
                detector.recordWrite(cache, "cache", "put");
            }
        };

        round(detector, scope, lookUpThenFill, lookUpThenFill, lookUpThenFill);

        SharedCollectionDetector.SharedCollectionReport report = detector.analyze();
        assertTrue(report.concurrentWriteViolations.isEmpty(),
                "every write held synchronized (cache): " + report.concurrentWriteViolations);
        assertEquals(1, report.mixedAccessViolations.size(), "the lock-free reads are the race: " + report);
    }

    @Test
    void unguardedWritersBesideUnguardedReadersAreStillConcurrentWrites() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        java.util.Map<Object, Object> cache = new java.util.HashMap<>();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable lookUpThenFill = () -> {
            detector.recordRead(cache, "cache", "get");
            detector.recordWrite(cache, "cache", "put");
        };

        round(detector, scope, lookUpThenFill, lookUpThenFill, lookUpThenFill);

        assertEquals(1, detector.analyze().concurrentWriteViolations.size(),
                "writes from three threads with no lock: " + detector.analyze());
    }

    @Test
    void everyAccessUnderTheLockStaysSilent() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        java.util.Map<Object, Object> cache = new java.util.HashMap<>();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        Runnable lookUpThenFill = () -> {
            synchronized (cache) {
                detector.recordRead(cache, "cache", "get");
                detector.recordWrite(cache, "cache", "put");
            }
        };

        round(detector, scope, lookUpThenFill, lookUpThenFill, lookUpThenFill);

        assertFalse(detector.analyze().hasIssues(), "E16: " + detector.analyze());
    }

    /**
     * Starts the next round on both clocks, the detector's own and the {@link SelfGuard.Scope}
     * its verdict reads, and runs each body on a fresh thread with the scope bound, released
     * together so their accesses overlap, as a run's workers are.
     */
    private static void round(SharedCollectionDetector detector, SelfGuard.Scope scope,
                              Runnable... bodies) throws InterruptedException {
        detector.markInvocationStart();
        scope.markInvocationStart();
        java.util.concurrent.CyclicBarrier start = new java.util.concurrent.CyclicBarrier(bodies.length);
        Thread[] workers = new Thread[bodies.length];
        for (int i = 0; i < bodies.length; i++) {
            Runnable body = bodies[i];
            workers[i] = new Thread(() -> {
                SelfGuard.Scope.bind(scope);
                try {
                    start.await();
                    body.run();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                } finally {
                    SelfGuard.Scope.unbind();
                }
            }, "round-worker-" + i);
            workers[i].start();
        }
        for (Thread worker : workers) {
            worker.join();
        }
    }

    /**
     * #812: every access built an {@code IdentityKey} and a capturing lambda for
     * {@code computeIfAbsent} and boxed its thread id, 72 bytes, which the run's allocation budget
     * had to absorb as noise.
     */
    @Test
    void recordingATrackedCollectionAllocatesNothingPerAccess() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();

        long bytes = RecordPathAllocation.measuredBytes(() -> {
            synchronized (list) {
                detector.recordRead(list, "list", "get");
                detector.recordWrite(list, "list", "add");
            }
        });

        long accesses = 2L * RecordPathAllocation.MEASURED_CALLS;
        assertTrue(bytes < 2 * RecordPathAllocation.CEILING, "recording a collection the detector already tracks allocated "
                + bytes + " bytes over " + accesses + " accesses; a state lookup or a thread-id "
                + "set started allocating per access");
    }

    /** The detector releases a subject the code under test dropped (#918). */
    @Test
    void doesNotKeepARecordedSubjectAlive() throws InterruptedException {
        SharedCollectionDetector d = new SharedCollectionDetector();
        AbstractInstanceDetectorTest.assertNotRetained(ArrayList::new, c -> d.recordWrite(c, null, "add"));
    }

    /**
     * Two threads read a map at once, then one writes it after the other's reads are ordered
     * before the write ({@code edge}), or without that ordering.
     */
    private static boolean readersThenOrderedWriterReported(boolean ordered) throws InterruptedException {
        return readersThenOrderedWriterReported(ordered, false);
    }

    private static boolean readersThenOrderedWriterReported(boolean ordered, boolean readAgainAfter)
            throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        java.util.Map<String, String> map = new HashMap<>();
        map.put("k", "v");
        detector.registerCollection(map, "read-phase-map", "HashMap");
        Object edge = new Object();
        java.util.concurrent.CountDownLatch bothRead = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch released = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch written = new java.util.concurrent.CountDownLatch(1);
        Thread writer = new Thread(() -> {
            detector.recordRead(map, "read-phase-map", "get");
            bothRead.countDown();
            try {
                released.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (ordered) {
                HappensBefore.acquire(edge); // as a barrier or a join would order it
            }
            detector.recordWrite(map, "read-phase-map", "put");
            written.countDown();
        }, "reader-then-writer");
        Thread reader = new Thread(() -> {
            detector.recordRead(map, "read-phase-map", "get");
            bothRead.countDown();
            try {
                bothRead.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            HappensBefore.release(edge);
            released.countDown();
            if (readAgainAfter) {
                try {
                    written.await(); // timing only: nothing orders this read after the write
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                detector.recordRead(map, "read-phase-map", "get");
            }
        }, "reader");
        writer.start();
        reader.start();
        writer.join();
        reader.join();
        return detector.analyze().hasIssues();
    }

    /**
     * One thread fills a list, publishes it through {@code published} and then reads it; the other
     * reads it once that read is done, after acquiring {@code published} or not. Optionally the
     * reader writes afterwards, or the builder writes again after the reader's read. The order of
     * the accesses is forced with latches, which the model does not see.
     */
    private static boolean builtThenReadReported(boolean acquire, boolean readerWrites,
                                                 boolean builderWritesAgain) throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        List<String> list = new ArrayList<>();
        detector.registerCollection(list, "built-list", "ArrayList");
        Object published = new Object();
        java.util.concurrent.CountDownLatch builderRead = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch readerDone = new java.util.concurrent.CountDownLatch(1);
        Thread builder = new Thread(() -> {
            detector.recordWrite(list, "built-list", "add");
            detector.recordWrite(list, "built-list", "add");
            HappensBefore.release(published); // as a ConcurrentHashMap.computeIfAbsent publishes
            detector.recordRead(list, "built-list", "get");
            builderRead.countDown();
            if (builderWritesAgain) {
                try {
                    readerDone.await(); // timing only
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                detector.recordWrite(list, "built-list", "add");
            }
        }, "builder");
        Thread reader = new Thread(() -> {
            try {
                builderRead.await(); // timing only: the builder's read is not ordered before this
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (acquire) {
                HappensBefore.acquire(published);
            }
            detector.recordRead(list, "built-list", "get");
            if (readerWrites) {
                detector.recordWrite(list, "built-list", "add");
            }
            readerDone.countDown();
        }, "reader");
        builder.start();
        reader.start();
        builder.join();
        reader.join();
        return detector.analyze().hasIssues();
    }

    /**
     * #1755: a list filled while a value was built, published through a ConcurrentHashMap and then
     * read both by the thread that built it and by one that got it from the map. The second read is
     * ordered after every write but not after the builder's own later read, and only reads overlap,
     * yet the window counted the writes against it and the list was reported.
     */
    @Test
    void aReadOrderedAfterTheLastWriteOverlappingOnlyReadsIsNotReported() throws InterruptedException {
        assertFalse(builtThenReadReported(true, false, false),
                "both reads follow every write, and reads cannot race reads");
    }

    @Test
    void aReadNotOrderedAfterTheWritesIsReported() throws InterruptedException {
        assertTrue(builtThenReadReported(false, false, false),
                "without the publication the read may overlap the writes");
    }

    @Test
    void aWriteAfterThePublicationOverlappingTheBuildersReadIsReported() throws InterruptedException {
        assertTrue(builtThenReadReported(true, true, false),
                "the reader's write is not ordered after the builder's later read");
    }

    @Test
    void theBuilderWritingAgainAfterTheOtherReadIsReported() throws InterruptedException {
        assertTrue(builtThenReadReported(true, false, true),
                "the builder's second write is not ordered after the other thread's read");
    }

    /**
     * #1499: two threads reading a map at once made its window shared for the rest of the round,
     * and a shared window looked for no hand-off again. Reads alone cannot race, and once both
     * readers' reads were ordered before a write, the write overlapped none of them, but it was
     * reported.
     */
    @Test
    void concurrentReadersOrderedBeforeALaterWriteAreNotSharing() throws InterruptedException {
        assertFalse(readersThenOrderedWriterReported(true),
                "both reads happen before the write, so nothing overlapped it");
    }

    @Test
    void aReaderReadingAgainUnorderedAfterTheHandOffWriteIsReported() throws InterruptedException {
        assertTrue(readersThenOrderedWriterReported(true, true),
                "the window started again at the write, but the other reader's next read is ordered"
                        + " after nothing the writer did, so it may overlap the write");
    }

    @Test
    void concurrentReadersWithAWriteOrderedAfterOnlyItsOwnReadAreReported() throws InterruptedException {
        assertTrue(readersThenOrderedWriterReported(false),
                "without the edge the other reader's read may overlap the write");
    }
    /**
     * #1499: a reader that reads again after a synchronization event. The hand-off has to follow
     * its latest read, not the one the window first saw, or a write ordered after only the earlier
     * read takes the instance over while the later one may overlap it.
     */
    @Test
    void aWriteOrderedAfterAReadersEarlierReadOnlyIsReported() throws InterruptedException {
        SharedCollectionDetector detector = new SharedCollectionDetector();
        java.util.Map<String, String> map = new HashMap<>();
        map.put("k", "v");
        detector.registerCollection(map, "reread-map", "HashMap");
        Object afterFirstRead = new Object();
        Object elsewhere = new Object();
        java.util.concurrent.CountDownLatch bothRead = new java.util.concurrent.CountDownLatch(2);
        java.util.concurrent.CountDownLatch reread = new java.util.concurrent.CountDownLatch(1);
        Thread writer = new Thread(() -> {
            detector.recordRead(map, "reread-map", "get");
            bothRead.countDown();
            try {
                reread.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            HappensBefore.acquire(afterFirstRead); // ordered after the other reader's first read only
            detector.recordWrite(map, "reread-map", "put");
        }, "writer");
        Thread reader = new Thread(() -> {
            detector.recordRead(map, "reread-map", "get");
            bothRead.countDown();
            try {
                bothRead.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            HappensBefore.release(afterFirstRead);
            HappensBefore.acquire(elsewhere); // a synchronization event: a new clock
            detector.recordRead(map, "reread-map", "get");
            reread.countDown();
        }, "reader");
        writer.start();
        reader.start();
        writer.join();
        reader.join();

        assertTrue(detector.analyze().hasIssues(),
                "the reader's second read is ordered before nothing the writer did");
    }

    // ---- #1620: retained state for collections that never left their thread ----

    @Test
    @org.junit.jupiter.api.DisplayName("#1620: collections one thread used and dropped leave no state behind, and are still counted")
    void confinedDroppedCollectionsLeaveNoState() throws Exception {
        SharedCollectionDetector d = new SharedCollectionDetector();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        java.lang.ref.WeakReference<java.util.List<Integer>> last = recordConfinedLists(d, scope, 500);
        for (int i = 0; i < 50 && (last.get() != null || d.states().size() > 2); i++) {
            System.gc();
            Thread.sleep(20);
            recordConfinedLists(d, scope, 1); // a first sighting is when collected states are let go
        }
        org.junit.jupiter.api.Assertions.assertNull(last.get(), "the lists were not collected");
        org.junit.jupiter.api.Assertions.assertTrue(d.states().size() <= 2,
                "states kept for lists no other thread touched: " + d.states().size());
        SharedCollectionDetector.SharedCollectionReport report = d.analyze();
        org.junit.jupiter.api.Assertions.assertFalse(report.hasIssues(), report.toString());
        org.junit.jupiter.api.Assertions.assertTrue(report.toString().contains("used by one thread each"), report.toString());
        java.lang.ref.Reference.reachabilityFence(scope);
    }

    @Test
    @org.junit.jupiter.api.DisplayName("#1620: a collection two threads wrote in one round keeps its finding after it dies")
    void aSharedCollectionKeepsItsFindingAfterItDies() throws Exception {
        SharedCollectionDetector d = new SharedCollectionDetector();
        SelfGuard.Scope scope = new SelfGuard.Scope();
        java.util.concurrent.atomic.AtomicReference<java.util.List<Integer>> holder =
                new java.util.concurrent.atomic.AtomicReference<>(new java.util.ArrayList<>());
        java.lang.ref.WeakReference<java.util.List<Integer>> ref = new java.lang.ref.WeakReference<>(holder.get());
        java.util.concurrent.CyclicBarrier both = new java.util.concurrent.CyclicBarrier(2);
        Thread[] workers = new Thread[2];
        for (int i = 0; i < 2; i++) {
            workers[i] = new Thread(() -> {
                SelfGuard.Scope.bind(scope);
                try {
                    both.await();
                    d.recordWrite(holder.get(), "shared", "add");
                    both.await();
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                } finally {
                    SelfGuard.Scope.unbind();
                }
            });
            workers[i].start();
        }
        for (Thread w : workers) {
            w.join();
        }
        holder.set(null);
        for (int i = 0; i < 50 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        org.junit.jupiter.api.Assertions.assertNull(ref.get(), "the list was not collected");
        recordConfinedLists(d, scope, 1);
        org.junit.jupiter.api.Assertions.assertEquals(1, d.analyze().concurrentWriteViolations.size(),
                "the evidence must outlive the list");
        java.lang.ref.Reference.reachabilityFence(scope);
    }

    /** Records {@code n} lists on one fresh thread, each written, read and dropped; {@return a weak reference to the last} */
    private static java.lang.ref.WeakReference<java.util.List<Integer>> recordConfinedLists(SharedCollectionDetector d,
            SelfGuard.Scope scope, int n) throws InterruptedException {
        @SuppressWarnings("unchecked")
        java.lang.ref.WeakReference<java.util.List<Integer>>[] last = new java.lang.ref.WeakReference[1];
        Thread t = new Thread(() -> {
            SelfGuard.Scope.bind(scope);
            try {
                for (int i = 0; i < n; i++) {
                    java.util.List<Integer> list = new java.util.ArrayList<>();
                    d.recordWrite(list, null, "add");
                    list.add(i);
                    d.recordRead(list, null, "get");
                    last[0] = new java.lang.ref.WeakReference<>(list);
                }
            } finally {
                SelfGuard.Scope.unbind();
            }
        });
        t.start();
        t.join();
        return last[0];
    }
}
