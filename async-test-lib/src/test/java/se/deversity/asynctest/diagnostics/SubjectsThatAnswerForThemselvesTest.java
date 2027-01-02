package se.deversity.asynctest.diagnostics;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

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

    /** A thread that refuses to be put in a map. */
    private static final class UnhashedThread extends Thread {

        private static final AtomicInteger ASKED = new AtomicInteger();

        UnhashedThread(Runnable work) {
            super(work, "unhashed");
        }

        @Override
        public int hashCode() {
            ASKED.incrementAndGet();
            throw new UnsupportedOperationException("hashCode");
        }

        @Override
        public boolean equals(Object other) {
            ASKED.incrementAndGet();
            throw new UnsupportedOperationException("equals");
        }
    }

    @Test
    @DisplayName("an analysis that looks through all live threads asks none for its hash, and still sees them (#2383)")
    void liveThreads() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        Thread beside = new UnhashedThread(() -> waitsHere(done));
        beside.start();
        ReentrantLock lock = new ReentrantLock();
        ReentrantLockDetector holders = new ReentrantLockDetector();
        holders.registerLock(lock, "lock");
        LockLeakDetector leaks = new LockLeakDetector();
        Thread leaker = new Thread(() -> {
            lock.lock();
            holders.recordLockAcquired(lock, "leaker");
            leaks.recordLockAcquired(lock, "lock");
        }, "leaker");
        leaker.start();
        leaker.join();

        new StaticInitDeadlockDetector().analyze();
        String held = holders.analyze().toString();
        String leaked = leaks.analyze().toString();
        List<Thread> live = SiteCapture.livePlatformThreads();

        done.countDown();
        beside.join();
        assertEquals(0, UnhashedThread.ASKED.get(), "the program's own code ran for a report");
        assertTrue(held.contains("which has finished"), held);
        assertTrue(leaked.contains("which has finished"), leaked);
        assertTrue(live.stream().anyMatch(thread -> thread == beside), "the live threads are " + live);
        assertTrue(live.stream().anyMatch(thread -> thread == Thread.currentThread()), "the live threads are " + live);
        assertTrue(live.stream().noneMatch(thread -> thread == leaker), "that one has ended");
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
