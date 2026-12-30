package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;
import se.deversity.asynctest.report.Violation;

import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** One engine used by two threads: in one direction, in both, and under a lock (#2328). */
class SharedSslEngineDetectorTest {

    private final SharedSslEngineDetector detector = new SharedSslEngineDetector();
    private final SSLEngine engine = SSLContext.getDefault().createSSLEngine();

    SharedSslEngineDetectorTest() throws NoSuchAlgorithmException {
    }

    private static void onAnotherThread(Runnable call) throws InterruptedException {
        Thread thread = new Thread(call, "other");
        thread.start();
        thread.join();
    }

    private void wrap() {
        detector.recordWrap(engine, "peer", Thread.currentThread());
    }

    private void unwrap() {
        detector.recordUnwrap(engine, "peer", Thread.currentThread());
    }

    private List<Violation> findings() {
        return detector.analyze().structuredViolations;
    }

    @Test
    void twoThreadsThatWrapAreReported() throws InterruptedException {
        wrap();
        onAnotherThread(this::wrap);

        Violation v = findings().get(0);
        assertEquals(1, findings().size());
        assertEquals("wrap", v.attributes().get("method"));
        assertEquals(2, v.attributes().get("threadCount"));
        assertEquals(IssueSeverity.HIGH, v.severity());
        assertTrue(v.message().contains("other") && v.message().contains("the records can be sent in another order"), v::message);
        assertTrue(detector.analyze().toString().contains("synchronized (outbound)"), "the report names the fix");
    }

    @Test
    void soAreTwoThreadsThatUnwrap() throws InterruptedException {
        unwrap();
        onAnotherThread(this::unwrap);

        assertEquals("unwrap", findings().get(0).attributes().get("method"));
        assertEquals(1, findings().size());
    }

    @Test
    void oneThreadPerDirectionIsSilent() throws InterruptedException {
        wrap();
        onAnotherThread(this::unwrap);
        wrap();

        assertTrue(findings().isEmpty(), findings()::toString);
        assertFalse(detector.analyze().toString().isBlank());
    }

    @Test
    void aLockPerDirectionIsEnough() throws InterruptedException {
        ReentrantLock outbound = new ReentrantLock();
        Runnable locked = () -> {
            HeldLocks.acquired(outbound);
            try {
                wrap();
            } finally {
                HeldLocks.released(outbound);
            }
        };
        locked.run();
        onAnotherThread(locked);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void theMonitorOfTheEngineIsALockLikeAnyOther() throws InterruptedException {
        Runnable locked = () -> {
            synchronized (engine) {
                wrap();
                unwrap();
            }
        };
        locked.run();
        onAnotherThread(locked);

        assertTrue(findings().isEmpty(), findings()::toString);
    }

    @Test
    void anEngineEachIsSilentAndAMissingOneIsIgnored() throws Exception {
        wrap();
        SSLEngine another = SSLContext.getDefault().createSSLEngine();
        onAnotherThread(() -> detector.recordWrap(another, "peer", Thread.currentThread()));
        detector.recordWrap(null, "peer", Thread.currentThread());
        detector.recordUnwrap(null, null, Thread.currentThread());

        assertTrue(findings().isEmpty(), findings()::toString);
    }
}
