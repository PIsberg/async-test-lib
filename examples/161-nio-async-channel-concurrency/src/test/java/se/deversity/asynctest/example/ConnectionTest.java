package se.deversity.asynctest.example;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.NioAsyncChannelConcurrencyDetector;
import se.deversity.asynctest.example.service.Connection;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.AsynchronousServerSocketChannel;
import java.nio.channels.AsynchronousSocketChannel;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for Connection.
 *
 * ========================================================================
 * DETECTOR: NioAsyncChannelConcurrencyDetector
 *           (DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY)
 * ========================================================================
 *
 * An AsynchronousSocketChannel allows one pending write. Two threads that
 * write at once get WritePendingException whenever their writes meet;
 * a retry loop hides it. And the buffer of a pending write belongs to
 * the proactor until it completes.
 *
 * THE BUG:
 *   - several threads writing one channel with no outbound queue or lock
 *   - clearing or refilling a buffer before its write completed
 *
 * THE FIX:
 *   - one writer at a time (a send lock or an outbound queue whose next
 *     write starts from the previous completion)
 */
class ConnectionTest {

    private static final int MESSAGE = 1 << 20;

    /** A loopback link whose peer reads only once {@link #startReading} is called. */
    static final class Link implements AutoCloseable {
        final AsynchronousSocketChannel client;
        final AtomicLong received = new AtomicLong();
        private final AsynchronousServerSocketChannel server;
        private final AsynchronousSocketChannel peer;
        private final long pauseMsPer64Kb;
        private Thread reader;

        Link(long pauseMsPer64Kb) throws Exception {
            this.pauseMsPer64Kb = pauseMsPer64Kb;
            server = AsynchronousServerSocketChannel.open().bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0));
            client = AsynchronousSocketChannel.open();
            client.connect(server.getLocalAddress()).get(5, TimeUnit.SECONDS);
            peer = server.accept().get(5, TimeUnit.SECONDS);
        }

        synchronized void startReading() {
            if (reader != null) {
                return;
            }
            reader = new Thread(() -> {
                ByteBuffer sink = ByteBuffer.allocate(64 * 1024);
                try {
                    int n;
                    while ((n = peer.read(sink).get()) > 0) {
                        received.addAndGet(n);
                        sink.clear();
                        if (pauseMsPer64Kb > 0) {
                            Thread.sleep(pauseMsPer64Kb);
                        }
                    }
                } catch (Exception closed) {
                    // the link was closed
                }
            }, "peer");
            reader.setDaemon(true);
            reader.start();
        }

        void waitFor(long bytes) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            while (received.get() < bytes && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertEquals(bytes, received.get(), "every byte arrived");
        }

        @Override
        public void close() throws Exception {
            client.close();
            peer.close();
            server.close();
        }
    }

    private static Connection.Probe recording(NioAsyncChannelConcurrencyDetector d) {
        return new Connection.Probe() {
            @Override
            public void writing(AsynchronousSocketChannel channel, ByteBuffer buf) {
                d.recordWrite(channel, buf);
            }

            @Override
            public void written(AsynchronousSocketChannel channel, ByteBuffer buf) {
                d.recordCompleted(channel, buf);
            }
        };
    }

    /**
     * Four senders send 1 MB messages while the peer is not reading, so the socket buffers fill and
     * a write stays pending; {@code stalled} says when to let the peer read. Returns the bytes sent.
     */
    private static long fourSendersOnAStalledLink(Link link, Connection connection,
            java.util.function.BooleanSupplier stalled) throws Exception {
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        AtomicLong sent = new AtomicLong();
        Thread[] senders = new Thread[4];
        for (int i = 0; i < senders.length; i++) {
            senders[i] = new Thread(() -> {
                while (!stop.get()) {
                    connection.send(new byte[MESSAGE]);
                    sent.addAndGet(MESSAGE);
                }
            }, "sender-" + i);
            senders[i].start();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!stalled.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        stop.set(true);
        link.startReading();
        for (Thread t : senders) {
            t.join(60_000);
        }
        return sent.get();
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. Four retrying senders on one channel whose peer is
    // slow: once a write is pending the others collide with it, the retry
    // hides that, and every byte still arrives.
    // -----------------------------------------------------------------------

    @Test
    void retryingSenders_overlapAndAreReported() throws Exception {
        var detector = new NioAsyncChannelConcurrencyDetector();
        try (Link link = new Link(0)) {
            long sent = fourSendersOnAStalledLink(link, Connection.retrying(link.client, recording(detector)),
                    () -> detector.analyze().hasIssues());
            link.waitFor(sent);
        }
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                .anyMatch(v -> "pendingOverlap".equals(v.attributes().get("issue"))
                        && v.severity() == IssueSeverity.HIGH), report::toString);
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. One message at a time: the others wait on the lock.
    // -----------------------------------------------------------------------

    @Test
    void serializedSenders_areSilent() throws Exception {
        var detector = new NioAsyncChannelConcurrencyDetector();
        long start = System.nanoTime();
        try (Link link = new Link(0)) {
            long sent = fourSendersOnAStalledLink(link, Connection.serialized(link.client, recording(detector)),
                    () -> System.nanoTime() - start > TimeUnit.MILLISECONDS.toNanos(500));
            link.waitFor(sent);
        }
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: a buffer refilled before its write completed.
    // -----------------------------------------------------------------------

    @Test
    void bufferRefilledInFlight_isCritical() {
        var detector = new NioAsyncChannelConcurrencyDetector();
        ByteBuffer buf = ByteBuffer.allocate(16);
        Object channel = new Object();
        detector.recordWrite(channel, buf);           // submitted; no completion recorded yet
        detector.recordBufferAccess(buf);             // buf.clear(); buf.put(next)
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("bufferInFlight", v.attributes().get("issue"));
        assertEquals(IssueSeverity.CRITICAL, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker sends a 256 KB message through
    // one shared serialized connection; failOn = HIGH fails the test on a
    // finding, so switching shared() to Connection.retrying turns it red.
    // -----------------------------------------------------------------------

    private static Link sharedLink;
    private static Connection shared;

    private static synchronized Connection shared() throws Exception {
        if (shared == null) {
            sharedLink = new Link(2);                 // the peer reads 64 KB every 2 ms
            sharedLink.startReading();
            shared = Connection.serialized(sharedLink.client,
                    recording(AsyncTestContext.nioAsyncChannelConcurrencyDetector()));
        }
        return shared;
    }

    @AfterAll
    static synchronized void closeShared() throws Exception {
        if (sharedLink != null) {
            sharedLink.close();
        }
    }

    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 60_000,
               includes = DetectorType.NIO_ASYNC_CHANNEL_CONCURRENCY, failOn = FailOn.HIGH)
    void sendsUnderTheRunner() throws Exception {
        shared().send(new byte[MESSAGE]);
    }
}
