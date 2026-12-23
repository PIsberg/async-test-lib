package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.StringWriter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BlockingIoUnderLockDetectorTest {

    /** Stands for a socket or file stream: anything not an in-memory buffer. */
    private static final Object SOCKET = new Object();

    private static Map<String, Object> only(BlockingIoUnderLockDetector d) {
        var report = d.analyze();
        assertEquals(1, report.structuredViolations.size(), report::toString);
        return report.structuredViolations.get(0).attributes();
    }

    private static void ioUnder(BlockingIoUnderLockDetector d, Object lock, String op) {
        synchronized (lock) {
            try (var held = HeldLocks.holding(lock)) {
                d.recordBlockingIo(SOCKET, op);
            }
        }
    }

    private static void onThread(String name, Runnable r) throws InterruptedException {
        Thread t = new Thread(r, name);
        t.start();
        t.join();
    }

    @Test
    void cleanWhenNothingRecorded() {
        var d = new BlockingIoUnderLockDetector();
        assertFalse(d.analyze().hasIssues());
        assertTrue(d.analyze().toString().contains("clean"));
    }

    @Test
    void ioWithNoLockHeldIsSilent() {
        var d = new BlockingIoUnderLockDetector();
        d.recordBlockingIo(SOCKET, "HttpClient.send");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void oneThreadUnderADeclaredMonitorIsMedium() {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        ioUnder(d, cache, "HttpClient.send");
        var report = d.analyze();
        assertEquals(IssueSeverity.MEDIUM, report.structuredViolations.get(0).severity(), report::toString);
        Map<String, Object> a = only(d);
        assertEquals("ioUnderLock", a.get("issue"));
        assertEquals("HttpClient.send", a.get("operation"));
        assertEquals(1, a.get("threads"));
    }

    @Test
    void twoThreadsUnderOneLockIsHigh() throws InterruptedException {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        onThread("t1", () -> ioUnder(d, cache, "executeQuery"));
        onThread("t2", () -> ioUnder(d, cache, "executeQuery"));
        var report = d.analyze();
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity());
        Map<String, Object> a = only(d);
        assertEquals("ioUnderSharedLock", a.get("issue"));
        assertEquals(2, a.get("threads"));
        assertEquals(2, a.get("count"));
    }

    @Test
    void aWaiterQueuedBehindTheIoIsHighFromOneThread() throws Exception {
        var d = new BlockingIoUnderLockDetector();
        var lock = new ReentrantLock();
        lock.lock();
        Thread waiter = new Thread(lock::lock, "waiter");
        try {
            waiter.setDaemon(true);
            waiter.start();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (!lock.hasQueuedThread(waiter) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(lock.hasQueuedThread(waiter), "premise: a thread is queued on the lock");
            d.recordBlockingIo(lock, SOCKET, "InetAddress.getByName");
        } finally {
            lock.unlock();
        }
        waiter.join(10_000);
        var report = d.analyze();
        assertEquals(IssueSeverity.HIGH, report.structuredViolations.get(0).severity(), report::toString);
        assertEquals("ioUnderSharedLock", only(d).get("issue"));
    }

    @Test
    void explicitLockThatIsNotHeldIsSilent() {
        var d = new BlockingIoUnderLockDetector();
        d.recordBlockingIo(new ReentrantLock(), SOCKET, "read");
        d.recordBlockingIo(new Object(), SOCKET, "read");
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aDeclaredLockTheThreadDoesNotHoldIsNotBelieved() {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        try (var held = HeldLocks.holding(cache)) {      // declared, but never entered
            d.recordBlockingIo(SOCKET, "read");
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void inMemoryTargetsAreSilent() {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        synchronized (cache) {
            try (var held = HeldLocks.holding(cache)) {
                d.recordBlockingIo(new ByteArrayOutputStream(), "write");
                d.recordBlockingIo(new StringWriter(), "write");
                d.recordBlockingIo(cache, new java.io.ByteArrayInputStream(new byte[1]), "read");
            }
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aStreamsLockOnItselfIsNotAFinding() {
        var d = new BlockingIoUnderLockDetector();
        OutputStream file = OutputStream.nullOutputStream();
        synchronized (file) {
            try (var held = HeldLocks.holding(file)) {
                d.recordBlockingIo(file, "flush");
                d.recordBlockingIo(file, file, "flush");
            }
        }
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void theInnermostConfirmedLockIsNamed() {
        var d = new BlockingIoUnderLockDetector();
        var outer = new ReentrantLock();
        Object inner = new Object();
        outer.lock();
        try (var o = HeldLocks.holding(outer); var i = HeldLocks.holding(inner)) {   // inner not entered
            d.recordBlockingIo(SOCKET, "read");
        } finally {
            outer.unlock();
        }
        var a = only(d);
        assertTrue(String.valueOf(a.get("lock")).contains("ReentrantLock"), a::toString);
        assertEquals(1, d.analyze().structuredViolations.size());
    }

    @Test
    void operationsAreListedAndAnalyzeIsIdempotent() {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        ioUnder(d, cache, "send");
        ioUnder(d, cache, "read");
        ioUnder(d, cache, "send");
        Map<String, Object> a = only(d);
        assertEquals(3, a.get("count"));
        assertEquals("read, send", a.get("operations"));
        assertEquals(d.analyze().violations, d.analyze().violations);
    }

    @Test
    void nullsAndReset() {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        synchronized (cache) {
            try (var held = HeldLocks.holding(cache)) {
                d.recordBlockingIo(null, null);
            }
            d.recordBlockingIo(null, SOCKET, "read");
        }
        var a = only(d);
        assertEquals("blocking I/O", a.get("operation"));
        d.reset();
        assertFalse(d.analyze().hasIssues());
    }

    @Test
    void aLockWithNoFindingIsNotRetained() throws InterruptedException {
        var d = new BlockingIoUnderLockDetector();
        AbstractInstanceDetectorTest.assertNotRetained(o -> d.recordBlockingIo(o, SOCKET, "read"));
    }

    @Test
    void concurrentRecordersAreAllCounted() throws InterruptedException {
        var d = new BlockingIoUnderLockDetector();
        Object cache = new Object();
        int threads = 8;
        var go = new CountDownLatch(1);
        var done = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) {
            new Thread(() -> {
                try {
                    go.await();
                    for (int k = 0; k < 100; k++) {
                        ioUnder(d, cache, "send");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    done.countDown();
                }
            }).start();
        }
        go.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        Map<String, Object> a = only(d);
        assertEquals(800, a.get("count"));
        assertEquals(threads, a.get("threads"));
        assertEquals(List.of("ioUnderSharedLock"), List.of(a.get("issue")));
    }
}
