package se.deversity.asynctest.example;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.DetectorType;
import se.deversity.asynctest.FailOn;
import se.deversity.asynctest.diagnostics.IssueSeverity;
import se.deversity.asynctest.diagnostics.NioSelectorConcurrencyDetector;
import se.deversity.asynctest.example.service.EventLoop;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Pipe;
import java.nio.channels.Selector;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Test for EventLoop.
 *
 * ========================================================================
 * DETECTOR: NioSelectorConcurrencyDetector
 *           (DetectorType.NIO_SELECTOR_CONCURRENCY)
 * ========================================================================
 *
 * A channel registered with a selector from another thread, while the
 * event loop is inside select(), is not part of that selection: on JDK 11
 * and later the register() returns at once, and the data waits for the
 * loop's timeout. The selector's key sets are not thread-safe either.
 *
 * THE BUG:
 *   - channel.register(selector, ...) off the loop thread, no wakeup()
 *   - selector.selectedKeys() read off the loop thread
 *
 * THE FIX:
 *   - queue the registration for the loop and call selector.wakeup()
 */
class EventLoopTest {

    private static final List<Pipe> PIPES = new ArrayList<>();

    @AfterAll
    static void closePipes() throws IOException {
        synchronized (PIPES) {
            for (Pipe p : PIPES) {
                p.source().close();
                p.sink().close();
            }
        }
    }

    /** A pipe with one byte waiting in it. */
    private static Pipe.SourceChannel readableSource() throws IOException {
        Pipe p = Pipe.open();
        synchronized (PIPES) {
            PIPES.add(p);
        }
        p.sink().write(ByteBuffer.wrap(new byte[] {7}));
        return p.source();
    }

    private static EventLoop.Probe recording(NioSelectorConcurrencyDetector d) {
        return new EventLoop.Probe() {
            @Override
            public void selecting(Selector selector) {
                d.recordSelect(selector);
            }

            @Override
            public void usingKeys(Selector selector) {
                d.recordKeySetAccess(selector);
            }

            @Override
            public void registered(Selector selector) {
                d.recordRegister(selector);
            }

            @Override
            public void wokeUp(Selector selector) {
                d.recordWakeup(selector);
            }
        };
    }

    private static long waitForBytes(EventLoop loop, long expected, long withinMs) throws InterruptedException {
        long deadline = System.nanoTime() + withinMs * 1_000_000;
        long start = System.nanoTime();
        while (loop.bytesRead() < expected && System.nanoTime() < deadline) {
            Thread.sleep(1);
        }
        return (System.nanoTime() - start) / 1_000_000;
    }

    // -----------------------------------------------------------------------
    // Part 1: the bug. A registration off the loop with no wakeup.
    // -----------------------------------------------------------------------

    @Test
    void directRegistration_isReported() throws Exception {
        var detector = new NioSelectorConcurrencyDetector();
        try (EventLoop loop = EventLoop.direct(recording(detector))) {
            Thread.sleep(50);                                 // the loop is inside select()
            loop.watch(readableSource());
            waitForBytes(loop, 1, 5_000);
            assertEquals(1, loop.bytesRead(), "read once the loop woke on its own");
        }
        var report = detector.analyze();
        assertTrue(report.structuredViolations.stream()
                .anyMatch(v -> "registerWithoutWakeup".equals(v.attributes().get("issue"))
                        && v.severity() == IssueSeverity.HIGH), report::toString);
    }

    // -----------------------------------------------------------------------
    // Part 2: the fix. The loop registers its own channels, woken to do it.
    // -----------------------------------------------------------------------

    @Test
    void queuedRegistration_isSilentAndPrompt() throws Exception {
        var detector = new NioSelectorConcurrencyDetector();
        try (EventLoop loop = EventLoop.queued(recording(detector))) {
            Thread.sleep(50);
            loop.watch(readableSource());
            long ms = waitForBytes(loop, 1, 5_000);
            assertEquals(1, loop.bytesRead());
            assertTrue(ms < EventLoop.SELECT_TIMEOUT_MS, "woken, not timed out: " + ms + " ms");
        }
        assertFalse(detector.analyze().hasIssues(), detector.analyze()::toString);
    }

    // -----------------------------------------------------------------------
    // Part 3: reading the selected keys from outside the loop is a race on a
    // set that is not thread-safe.
    // -----------------------------------------------------------------------

    @Test
    void keySetReadOffTheLoop_isReported() throws Exception {
        var detector = new NioSelectorConcurrencyDetector();
        try (Selector selector = Selector.open()) {
            Thread loop = new Thread(() -> {
                detector.recordSelect(selector);
                try {
                    selector.selectNow();
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }, "event-loop");
            loop.start();
            loop.join();
            detector.recordKeySetAccess(selector);
            selector.selectedKeys().size();
        }
        assertEquals("keySetRace", detector.analyze().structuredViolations.get(0).attributes().get("issue"));
    }

    // -----------------------------------------------------------------------
    // Part 4: under the runner. Every worker hands a readable pipe to one
    // shared queued loop and waits for its byte; failOn = HIGH fails the test
    // on a finding, so switching shared() to EventLoop.direct turns it red.
    // The first worker starts the loop, so its thread belongs to the run, and
    // the probe holds the run's detector rather than looking it up from the
    // loop thread after the run has ended.
    // -----------------------------------------------------------------------

    private static EventLoop shared;

    private static synchronized EventLoop shared() {
        if (shared == null) {
            shared = EventLoop.queued(recording(AsyncTestContext.nioSelectorConcurrencyDetector()));
        }
        return shared;
    }

    @AfterAll
    static synchronized void closeShared() {
        if (shared != null) {
            shared.close();
        }
    }

    @AsyncTest(threads = 4, invocations = 10, timeoutMs = 60_000,
               includes = DetectorType.NIO_SELECTOR_CONCURRENCY, failOn = FailOn.HIGH)
    void watchesUnderTheRunner() throws Exception {
        EventLoop loop = shared();
        long before = loop.bytesRead();
        loop.watch(readableSource());
        assertTrue(waitForBytes(loop, before + 1, 5_000) < 5_000, "the loop never read the byte");
    }
}
