package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousChannelGroup;
import java.nio.channels.AsynchronousFileChannel;
import java.nio.channels.AsynchronousServerSocketChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.channels.WritePendingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NioAsyncChannelConcurrencyDetectorTest {

    private static List<Object> issues(NioAsyncChannelConcurrencyDetector d) {
        return d.analyze().structuredViolations.stream().map(v -> v.attributes().get("issue")).toList();
    }

    private static void onThread(String name, Runnable r) throws InterruptedException {
        Thread t = new Thread(r, name);
        t.start();
        t.join();
    }

    // ---- Unordered woven submissions (#2190) ----

    /** Submits a woven write of a fresh buffer and completes it at once, as an awaited write does. */
    private static void awaitedWovenWrite(NioAsyncChannelConcurrencyDetector d, Object channel) {
        ByteBuffer buf = ByteBuffer.allocate(4);
        d.recordWovenWrite(channel, buf);
        d.recordCompleted(channel, buf);
    }

    @Test
    void wovenWritesFromTwoThreadsWithNothingOrderingThemAreReportedThoughTheyNeverMet()
            throws InterruptedException {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        onThread("writer-1", () -> awaitedWovenWrite(d, channel));
        onThread("writer-2", () -> awaitedWovenWrite(d, channel));
        assertEquals(List.of("unorderedSubmission"), issues(d));
    }

    @Test
    void wovenWritesUnderOneConfirmedJvmLockAreSilent() throws InterruptedException {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        var writers = new ReentrantLock();
        Runnable guarded = () -> {
            writers.lock();
            try (var held = HeldLocks.holding(writers)) {
                awaitedWovenWrite(d, channel);
            } finally {
                writers.unlock();
            }
        };
        onThread("writer-1", guarded);
        onThread("writer-2", guarded);
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void wovenWritesTheModelOrdersAreSilent() throws InterruptedException {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        awaitedWovenWrite(d, channel);
        Thread next = new Thread(() -> awaitedWovenWrite(d, channel), "writer-2");
        HappensBefore.fork(next);
        next.start();
        next.join();
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void wovenWritesInDifferentRoundsAreNotCompared() throws InterruptedException {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        onThread("writer-1", () -> awaitedWovenWrite(d, channel));
        d.markInvocationStart();
        onThread("writer-2", () -> awaitedWovenWrite(d, channel));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void handRecordedWritesAreNotJudgedForOrder() throws InterruptedException {
        // Without the agent a synchronized writer queue leaves no edge and no lockset, so the
        // rule would report correct code: it only judges what the agent fed.
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        Runnable recorded = () -> {
            ByteBuffer buf = ByteBuffer.allocate(4);
            d.recordWrite(channel, buf);
            d.recordCompleted(channel, buf);
        };
        onThread("writer-1", recorded);
        onThread("writer-2", recorded);
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void anAsynchronousFileChannelIsNotJudgedForOrder() throws Exception {
        var d = new NioAsyncChannelConcurrencyDetector();
        Path file = Files.createTempFile("async-order", ".bin");
        try (AsynchronousFileChannel channel = AsynchronousFileChannel.open(file, StandardOpenOption.WRITE)) {
            onThread("writer-1", () -> awaitedWovenWrite(d, channel));
            onThread("writer-2", () -> awaitedWovenWrite(d, channel));
        } finally {
            Files.deleteIfExists(file);
        }
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new NioAsyncChannelConcurrencyDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void aSecondWriteWhileOneIsPendingIsAnOverlap() throws InterruptedException {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        d.recordWrite(channel, ByteBuffer.allocate(8));
        onThread("heartbeat", () -> d.recordWrite(channel, ByteBuffer.allocate(8)));
        var report = d.analyze();
        assertEquals(List.of("pendingOverlap"), issues(d), report::toString);
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        Map<String, Object> a = report.structuredViolations.get(0).attributes();
        assertEquals("write", a.get("operation"));
        assertTrue(String.valueOf(a.get("last")).contains("heartbeat"));
    }

    @Test
    void aWriteAfterTheLastOneCompletedIsSilent() {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        ByteBuffer first = ByteBuffer.allocate(8);
        d.recordWrite(channel, first);
        d.recordCompleted(channel, first);
        d.recordWrite(channel, ByteBuffer.allocate(8));
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void aPendingReadAndAPendingWriteMayOverlap() {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        d.recordRead(channel, ByteBuffer.allocate(8));
        d.recordWrite(channel, ByteBuffer.allocate(8));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void twoPendingReadsOverlap() {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        d.recordRead(channel, ByteBuffer.allocate(8));
        d.recordRead(channel, ByteBuffer.allocate(8));
        assertEquals(List.of("pendingOverlap"), issues(d));
        assertEquals("read", d.analyze().structuredViolations.get(0).attributes().get("operation"));
    }

    @Test
    void writesOnTwoChannelsAreIndependent() {
        var d = new NioAsyncChannelConcurrencyDetector();
        d.recordWrite(new Object(), ByteBuffer.allocate(8));
        d.recordWrite(new Object(), ByteBuffer.allocate(8));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aFileChannelAllowsConcurrentOperations() throws IOException {
        var d = new NioAsyncChannelConcurrencyDetector();
        Path file = Files.createTempFile("async", ".bin");
        try (AsynchronousFileChannel ch = AsynchronousFileChannel.open(file, StandardOpenOption.WRITE)) {
            d.recordWrite(ch, ByteBuffer.allocate(8));
            d.recordWrite(ch, ByteBuffer.allocate(8));
        } finally {
            Files.deleteIfExists(file);
        }
        assertFalse(d.analyze().hasIssues(), () -> d.analyze().toString());
    }

    @Test
    void touchingABufferWhileItsWriteIsPendingIsCritical() {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        ByteBuffer buf = ByteBuffer.allocate(8);
        d.recordWrite(channel, buf);
        d.recordBufferAccess(buf);                  // buf.clear() on the submitting thread
        var report = d.analyze();
        assertEquals(List.of("bufferInFlight"), issues(d), report::toString);
        assertEquals(IssueSeverity.CRITICAL, report.structuredViolations.get(0).severity());
    }

    @Test
    void submittingALeasedBufferAgainIsCritical() {
        var d = new NioAsyncChannelConcurrencyDetector();
        ByteBuffer buf = ByteBuffer.allocate(8);
        d.recordRead(new Object(), buf);
        d.recordWrite(new Object(), buf);
        assertEquals(List.of("bufferInFlight"), issues(d));
    }

    @Test
    void touchingABufferAfterItsCompletionIsSilent() {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        ByteBuffer buf = ByteBuffer.allocate(8);
        d.recordWrite(channel, buf);
        d.recordCompleted(channel, buf);
        d.recordBufferAccess(buf);
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void anotherBufferIsNotLeased() {
        var d = new NioAsyncChannelConcurrencyDetector();
        d.recordWrite(new Object(), ByteBuffer.allocate(8));
        d.recordBufferAccess(ByteBuffer.allocate(8));
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aGroupLeftRunningAtRoundEndIsReported() throws IOException {
        var d = new NioAsyncChannelConcurrencyDetector();
        AsynchronousChannelGroup group = AsynchronousChannelGroup.withFixedThreadPool(1, Executors.defaultThreadFactory());
        try {
            d.recordGroupCreated(group);
            d.markInvocationStart();
            var report = d.analyze();
            assertEquals(List.of("unshutdownGroup"), issues(d), report::toString);
            assertEquals(IssueSeverity.MEDIUM, report.structuredViolations.get(0).severity());
        } finally {
            group.shutdownNow();
        }
    }

    @Test
    void aGroupShutDownInTheRoundIsSilent() throws IOException {
        var d = new NioAsyncChannelConcurrencyDetector();
        AsynchronousChannelGroup group = AsynchronousChannelGroup.withFixedThreadPool(1, Executors.defaultThreadFactory());
        d.recordGroupCreated(group);
        group.shutdown();
        d.markInvocationStart();
        assertFalse(d.analyze().hasIssues());
    }

    /** Premise: on a real socket whose peer does not read, a large write stays pending. */
    @Test
    void realSocketSecondWriteWhilePendingThrowsAndIsRecorded() throws Exception {
        var d = new NioAsyncChannelConcurrencyDetector();
        try (AsynchronousServerSocketChannel server = AsynchronousServerSocketChannel.open()
                     .bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
             AsynchronousSocketChannel client = AsynchronousSocketChannel.open()) {
            client.connect(server.getLocalAddress()).get(5, TimeUnit.SECONDS);
            try (AsynchronousSocketChannel peer = server.accept().get(5, TimeUnit.SECONDS)) {
                // A write completes as soon as any bytes are taken, so fill the socket buffers first:
                // keep writing until one is still pending after 200 ms.
                ByteBuffer big = ByteBuffer.allocate(4 << 20);
                Future<Integer> pending = null;
                for (int i = 0; i < 200 && pending == null; i++) {
                    big.clear();
                    d.recordWrite(client, big);
                    Future<Integer> f = client.write(big);
                    try {
                        f.get(200, TimeUnit.MILLISECONDS);
                        d.recordCompleted(client, big);
                    } catch (java.util.concurrent.TimeoutException stillPending) {
                        pending = f;
                    }
                }
                assertTrue(pending != null, "premise: the peer never reads, so a write stays pending");
                ByteBuffer ping = ByteBuffer.wrap(new byte[] {1});
                d.recordWrite(client, ping);
                assertThrows(WritePendingException.class, () -> client.write(ping));
                d.recordBufferAccess(big);
                assertFalse(pending.isDone(), "premise: the big write is still pending");
                client.close();
            }
        }
        assertEquals(java.util.Set.of("pendingOverlap", "bufferInFlight"), java.util.Set.copyOf(issues(d)),
                () -> d.analyze().toString());
    }

    @Test
    void roundsAccumulateCountsAndAnalyzeIsIdempotent() {
        var d = new NioAsyncChannelConcurrencyDetector();
        Object channel = new Object();
        for (int round = 0; round < 3; round++) {
            d.markInvocationStart();
            ByteBuffer first = ByteBuffer.allocate(8);
            d.recordWrite(channel, first);
            d.recordWrite(channel, ByteBuffer.allocate(8));
            d.recordCompleted(channel, first);
        }
        var a = d.analyze();
        assertEquals(1, a.structuredViolations.size(), a::toString);
        assertEquals(3, a.structuredViolations.get(0).attributes().get("count"));
        assertEquals(a.violations, d.analyze().violations);
    }

    @Test
    void nullsAndReset() {
        var d = new NioAsyncChannelConcurrencyDetector();
        d.recordRead(null, ByteBuffer.allocate(1));
        d.recordWrite(new Object(), null);
        d.recordCompleted(null, null);
        d.recordBufferAccess(null);
        d.recordGroupCreated(null);
        assertFalse(d.analyze().hasIssues());
        Object channel = new Object();
        d.recordWrite(channel, ByteBuffer.allocate(1));
        d.recordWrite(channel, ByteBuffer.allocate(1));
        assertTrue(d.analyze().hasIssues());
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }
}
