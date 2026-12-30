package se.deversity.asynctest.example;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.SharedSslEngineDetector;

import java.nio.ByteBuffer;
import java.security.NoSuchAlgorithmException;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for TlsSender.
 *
 * ========================================================================
 * DETECTOR: SharedSslEngineDetector (DetectorType.SHARED_SSL_ENGINE)
 * ========================================================================
 *
 * TLS numbers its records, so they have to be sent in the order they were made in.
 *
 * THE BUG:
 *   - TlsSender.send: two threads wrap, and their records reach the queue in either order
 *
 * THE FIX:
 *   - TlsSender.sendInOrder: one lock around wrap and the queue
 *
 * The engine here is a client that has met no peer yet: its first record is the start of the handshake.
 */
class TlsSenderTest {

    private static final SSLEngine ENGINE = client();

    private final TlsSender sender = new TlsSender(ENGINE, () -> AsyncTestContext.sharedSslEngineDetector()
            .recordWrap(ENGINE, "to the peer", Thread.currentThread()));

    private static SSLEngine client() {
        try {
            SSLEngine engine = SSLContext.getDefault().createSSLEngine();
            engine.setUseClientMode(true);
            return engine;
        } catch (NoSuchAlgorithmException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static ByteBuffer message() {
        return ByteBuffer.wrap("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    // -----------------------------------------------------------------------
    // Part 1: on one thread both do the same.
    // -----------------------------------------------------------------------

    @Test
    void bothQueueWhatWrapMade() throws SSLException {
        TlsSender alone = new TlsSender(client(), () -> { });
        alone.send(message());
        alone.sendInOrder(message());

        assertEquals(2, alone.queued());
    }

    // -----------------------------------------------------------------------
    // Part 2: the bug, seen by the detector.
    // -----------------------------------------------------------------------

    @Test
    void sendOnTwoThreads_isReported() throws InterruptedException {
        var detector = new SharedSslEngineDetector();
        SSLEngine engine = client();
        TlsSender shared = new TlsSender(engine, () -> detector.recordWrap(engine, "to the peer", Thread.currentThread()));
        Runnable sending = () -> {
            try {
                shared.send(message());
            } catch (SSLException e) {
                throw new IllegalStateException(e);
            }
        };
        Thread first = new Thread(sending, "first");
        Thread second = new Thread(sending, "second");
        first.start();
        second.start();
        first.join();
        second.join();

        assertEquals(2, shared.queued());
        var v = detector.analyze().structuredViolations.get(0);
        assertEquals("wrap", v.attributes().get("method"));
        assertEquals(IssueSeverity.HIGH, v.severity());
    }

    // -----------------------------------------------------------------------
    // Part 3: under the runner. failOn = HIGH turns send red.
    // -----------------------------------------------------------------------

    private void send() throws SSLException {
        sender.sendInOrder(message());
    }

    @AsyncTest(threads = 4, invocations = 5, includes = {DetectorType.SHARED_SSL_ENGINE},
               failOn = FailOn.HIGH)
    void messagesUnderTheRunner() throws SSLException {
        send();
        assertTrue(sender.queued() > 0);
    }
}
