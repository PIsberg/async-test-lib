package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The unsafe accesses themselves (after an unmap, past a truncation) crash the JVM, so these tests
 * record them without performing them; the buffers are real mappings of a real file.
 */
class MappedByteBufferLifecycleRaceDetectorTest {

    private Path file;
    private FileChannel channel;

    @BeforeEach
    void open() throws IOException {
        file = Files.createTempFile("mapped", ".bin");
        file.toFile().deleteOnExit();
        channel = FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE);
    }

    @AfterEach
    void close() throws IOException {
        channel.close();
        try {
            Files.deleteIfExists(file);
        } catch (IOException stillMapped) {
            // Windows keeps a mapped file until the mapping is collected; deleteOnExit has it
        }
    }

    private MappedByteBuffer map(MappedByteBufferLifecycleRaceDetector d, long position, long size) throws IOException {
        MappedByteBuffer m = channel.map(FileChannel.MapMode.READ_WRITE, position, size);
        d.recordMapped(file, m, position);
        return m;
    }

    private static List<Object> issues(MappedByteBufferLifecycleRaceDetector d) {
        return d.analyze().structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
    }

    private static void onThread(String name, Runnable r) throws InterruptedException {
        Thread t = new Thread(r, name);
        t.start();
        t.join();
    }

    // ---- Unmaps unordered after another thread's use (#2191) ----

    @Test
    void aWovenUnmapWithNothingOrderingItAfterAnotherThreadsUseIsReported() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 64);
        onThread("reader", () -> d.recordWovenAccess(m));
        onThread("closer", () -> d.recordWovenUnmap(m));
        assertEquals(List.of("unorderedUnmap"), issues(d));
    }

    @Test
    void aWovenUnmapTheModelOrdersAfterTheUseIsSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 64);
        Thread reader = new Thread(() -> d.recordWovenAccess(m), "reader");
        reader.start();
        reader.join();
        HappensBefore.join(reader);
        d.recordWovenUnmap(m);
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aWovenUnmapUnderTheWriteLockOfTheReadersReadWriteLockIsSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 64);
        ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
        onThread("reader", () -> {
            rw.readLock().lock();
            try (var held = HeldLocks.holding(rw)) {
                ByteBuffer view = m.slice(0, 8);
                d.recordView(m, view, 0);
                d.recordWovenAccess(view);
            } finally {
                rw.readLock().unlock();
            }
        });
        onThread("closer", () -> {
            rw.writeLock().lock();
            try (var held = HeldLocks.holding(rw)) {
                d.recordWovenUnmap(m);
            } finally {
                rw.writeLock().unlock();
            }
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aWovenUnmapAfterTheSameThreadsUseIsSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 64);
        onThread("owner", () -> {
            d.recordWovenAccess(m);
            d.recordWovenUnmap(m);
        });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aUseInAnEarlierRoundIsNotComparedWithTheUnmap() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 64);
        onThread("reader", () -> d.recordWovenAccess(m));
        d.markInvocationStart();
        onThread("closer", () -> d.recordWovenUnmap(m));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void handRecordedUseAndUnmapAreNotJudgedForOrder() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 64);
        onThread("reader", () -> d.recordAccess(m));
        onThread("closer", () -> d.recordUnmap(m));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new MappedByteBufferLifecycleRaceDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void concurrentSliceReadsOnALiveMappingAreSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 8192);
        ByteBuffer a = m.slice(0, 4096);
        ByteBuffer b = m.slice(4096, 4096);
        d.recordView(m, a, 0);
        d.recordView(m, b, 4096);
        onThread("reader-1", () -> { d.recordAccess(a); a.get(0); });
        onThread("reader-2", () -> { d.recordAccess(b); b.get(0); });
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aSliceUsedAfterItsRootWasUnmappedIsCritical() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 4096);
        ByteBuffer view = m.slice(0, 1024);
        d.recordView(m, view, 0);
        d.recordUnmap(m);                              // Unsafe.invokeCleaner(m) on the closing thread
        onThread("reader", () -> d.recordAccess(view));
        var report = d.analyze();
        assertEquals(List.of("useAfterUnmap"), issues(d), report::toString);
        assertEquals(IssueSeverity.CRITICAL, report.structuredViolations.get(0).severity());
        Map<String, Object> a = report.structuredViolations.get(0).attributes();
        assertEquals("mapping@1", a.get("mapping"));
        assertTrue(String.valueOf(a.get("last")).contains("reader"));
        assertTrue(String.valueOf(a.get("last")).contains("unmapped it"), String.valueOf(a.get("last")));
    }

    @Test
    void aViewOfAViewBelongsToTheSameRoot() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 4096);
        ByteBuffer dup = m.duplicate();
        d.recordView(m, dup, 0);
        ByteBuffer inner = dup.slice(100, 10);
        d.recordView(dup, inner, 100);
        d.recordUnmap(dup);                            // through a view: still the root
        d.recordAccess(inner);
        assertEquals(List.of("useAfterUnmap"), issues(d));
    }

    @Test
    void unmappingAfterEveryReaderFinishedIsSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 4096);
        ByteBuffer view = m.slice(0, 1024);
        d.recordView(m, view, 0);
        onThread("reader", () -> { d.recordAccess(view); view.get(0); });
        d.recordUnmap(m);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void truncatingBelowALiveMappingIsHigh() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        map(d, 0, 8192);
        d.recordTruncate(file, 4096);                 // channel.truncate(4096)
        var report = d.analyze();
        assertEquals(List.of("truncatedUnderMapping"), issues(d), report::toString);
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        assertEquals(file.getFileName().toString(), report.structuredViolations.get(0).attributes().get("file"));
    }

    @Test
    void accessPastTheTruncationIsCriticalAndBelowItIsNot() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 8192);
        ByteBuffer low = m.slice(0, 4096);
        ByteBuffer high = m.slice(4096, 4096);
        d.recordView(m, low, 0);
        d.recordView(m, high, 4096);
        d.recordTruncate(file, 4096);
        onThread("low-reader", () -> d.recordAccess(low));
        assertEquals(List.of("truncatedUnderMapping"), issues(d), "the low slice is still backed by the file");
        onThread("high-reader", () -> d.recordAccess(high));
        assertTrue(issues(d).contains("accessPastTruncation"));
        assertEquals(IssueSeverity.CRITICAL, d.analyze().structuredViolations.stream()
                .filter(v -> "accessPastTruncation".equals(v.attributes().get("issue"))).findFirst()
                .orElseThrow().severity());
    }

    @Test
    void truncatingAfterTheUnmapIsSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 8192);
        d.recordUnmap(m);
        d.recordTruncate(file, 0);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void truncatingAboveTheMappingIsSilent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        map(d, 0, 4096);
        d.recordTruncate(file, 8192);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aMappingOfAnotherFileIsNotTruncated() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        map(d, 0, 4096);
        d.recordTruncate(file.resolveSibling("other-" + file.getFileName()), 0);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void untrackedBuffersAreIgnored() {
        var d = new MappedByteBufferLifecycleRaceDetector();
        ByteBuffer plain = ByteBuffer.allocate(8);
        d.recordAccess(plain);
        d.recordUnmap(plain);
        d.recordView(plain, plain.duplicate(), 0);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void countsAccumulateAndAnalyzeIsIdempotent() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        MappedByteBuffer m = map(d, 0, 4096);
        d.recordUnmap(m);
        d.recordAccess(m);
        d.recordAccess(m);
        d.recordAccess(m);
        var a = d.analyze();
        assertEquals(3, a.structuredViolations.get(0).attributes().get("count"));
        assertEquals(a.violations, d.analyze().violations);
    }

    @Test
    void aDroppedMappingIsNotHeld() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        WeakReference<MappedByteBuffer> ref = new WeakReference<>(map(d, 0, 4096));
        IdentityKey.forgetLookup();                  // the thread's lookup key holds the last instance
        for (int i = 0; i < 50 && ref.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        assertNull(ref.get(), "the detector must not keep a mapping alive");
        d.recordTruncate(file, 0);
        assertFalse(d.analyze().hasIssues(), "a collected mapping is unmapped, so the truncate is safe");
    }

    @Test
    void nullsAndReset() throws Exception {
        var d = new MappedByteBufferLifecycleRaceDetector();
        d.recordMapped(null, ByteBuffer.allocate(1), 0);
        d.recordMapped(file, null, 0);
        d.recordView(null, null, 0);
        d.recordAccess(null);
        d.recordUnmap(null);
        d.recordTruncate(null, 0);
        assertFalse(d.analyze().hasIssues());
        MappedByteBuffer m = map(d, 0, 4096);
        d.recordUnmap(m);
        d.recordAccess(m);
        assertTrue(d.analyze().hasIssues());
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }
}
