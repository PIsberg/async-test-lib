package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A thread or a pool whose class overrides what a detector asks it (#2367). Its own code may throw, and then a recording
 * call threw in the body of a correct test, or one such pool cost every other pool its report.
 */
class SubjectsThatAnswerForThemselvesTest {

    /** A pool that refuses every question a detector has. */
    private static final class ReticentPool extends ThreadPoolExecutor {

        ReticentPool(ThreadFactory threads) {
            super(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), threads);
        }

        @Override
        public ThreadFactory getThreadFactory() {
            throw new UnsupportedOperationException("getThreadFactory");
        }

        @Override
        public int getCorePoolSize() {
            throw new UnsupportedOperationException("getCorePoolSize");
        }

        @Override
        public boolean isShutdown() {
            throw new UnsupportedOperationException("isShutdown");
        }
    }

    /** A thread that keeps its stack to itself. */
    private static final class ReticentThread extends Thread {

        ReticentThread(Runnable work) {
            super(work, "reticent");
        }

        @Override
        public StackTraceElement[] getStackTrace() {
            throw new UnsupportedOperationException("getStackTrace");
        }
    }

    @Test
    @DisplayName("a pool that does not name its factory is left alone, one that does is still judged")
    void virtualThreadPooling() {
        VirtualThreadPoolingDetector detector = new VirtualThreadPoolingDetector();
        ReticentPool reticent = new ReticentPool(Thread.ofVirtual().factory());
        ThreadPoolExecutor open = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                Thread.ofVirtual().factory());

        detector.registerExecutor(reticent, "reticent");
        detector.registerExecutor(open, "open");

        String report = detector.analyze().toString();
        assertFalse(report.contains("reticent"), report);
        assertTrue(report.contains("'open'"), report);
        reticent.shutdownNow();
        open.shutdownNow();
    }

    @Test
    @DisplayName("a pool that does not say its size counts as one of unknown size")
    void threadPoolDeadlock() {
        ThreadPoolDeadlockDetector detector = new ThreadPoolDeadlockDetector();
        ReticentPool pool = new ReticentPool(Thread::new);

        detector.registerPool(pool, "reticent");
        detector.recordNestedSubmission(pool, "reticent");

        assertTrue(detector.analyze().hasDeadlockRisk(), "like a pool whose class the detector does not know");
        pool.shutdownNow();
    }

    @Test
    @DisplayName("a pool that does not say whether it is shut down costs no other pool its report")
    void executorShutdown() {
        ExecutorShutdownDetector detector = new ExecutorShutdownDetector();
        ReticentPool reticent = new ReticentPool(Thread::new);
        ThreadPoolExecutor open = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        detector.recordExecutorCreated(reticent, "reticent");
        detector.recordTaskSubmitted(reticent);
        detector.recordExecutorCreated(open, "open");
        detector.recordTaskSubmitted(open);

        String report = detector.analyze().toString();
        assertFalse(report.contains("reticent"), report);
        assertTrue(report.contains("open: 1 task(s) submitted but shutdown() never called"), report);
        reticent.shutdownNow();
        open.shutdownNow();
    }

    @Test
    @DisplayName("the stack of a thread that keeps it to itself is read from the JVM")
    void stackOfAnotherThread() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        ReticentThread thread = new ReticentThread(() -> waitsHere(done));
        thread.start();
        while (thread.getState() != Thread.State.WAITING) {
            LockSupport.parkNanos(1_000_000);
        }

        StackTraceElement[] stack = SiteCapture.stackOf(thread);

        assertTrue(Arrays.stream(stack).anyMatch(frame -> "waitsHere".equals(frame.getMethodName())), Arrays.toString(stack));
        done.countDown();
        thread.join();
        assertEquals(0, SiteCapture.stackOf(thread).length, "a thread that ended has none, as Thread says");
    }

    @Test
    @DisplayName("so is its own, where a detector records on it, and the line found is the user's")
    void stackOfTheCallingThread() throws InterruptedException {
        ThreadPoolDeadlockDetector detector = new ThreadPoolDeadlockDetector();
        ThreadPoolExecutor pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>());
        detector.registerPool(pool, "pool");
        StackTraceElement[][] own = new StackTraceElement[1][];
        Throwable[] thrown = new Throwable[1];
        ReticentThread thread = new ReticentThread(() -> {
            detector.recordNestedSubmission(pool, "pool");
            own[0] = SiteCapture.stackOf(Thread.currentThread());
        });
        thread.setUncaughtExceptionHandler((t, e) -> thrown[0] = e);
        thread.start();
        thread.join();

        pool.shutdownNow();

        assertNull(thrown[0], "a recording call threw what the thread's own code threw");
        assertTrue(detector.analyze().hasDeadlockRisk(), "and the call was recorded");
        StackTraceElement site = SiteCapture.firstUserFrame(own[0]);
        assertEquals(SubjectsThatAnswerForThemselvesTest.class.getName(), site == null ? null : site.getClassName());
    }

    private static void waitsHere(CountDownLatch done) {
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
