package se.deversity.asynctest.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import se.deversity.asynctest.AsyncTestConfig;
import se.deversity.asynctest.AsyncTestRunner;

/**
 * What a run lets the clocks forget: the threads that had ended before it began (#2342).
 *
 * <p>Each entry is 12 bytes in every stamp built, and a suite whose tests share one lock carried the workers of every
 * run before along. A thread that was still there when the run began can record in it, so its entry has to stay.
 */
class ClockAcrossRunsTest {

    private static final int THREADS = 4;

    @Test
    @DisplayName("the test thread's clock is no wider after twenty runs than after one")
    void theClockDoesNotGrowWithTheRuns() throws Throwable {
        ReentrantLock shared = new ReentrantLock();
        int afterOne = 0;
        for (int i = 0; i < 20; i++) {
            run(false, () -> {
                HappensBefore.acquire(shared);
                HappensBefore.release(shared);
            });
            HappensBefore.acquire(shared);
            HappensBefore.release(shared);
            if (i == 0) {
                afterOne = HappensBefore.current().size();
            }
        }

        assertGrewByLessThan(3 * THREADS, afterOne);
    }

    @Test
    @DisplayName("nor does it grow with the helper threads the bodies start")
    void theClockDoesNotGrowWithTheHelpers() throws Throwable {
        Object shared = new Object();
        int perRun = 2 * THREADS * 3; // a virtual worker and a helper for each body
        int afterOne = 0;
        for (int i = 0; i < 10; i++) {
            run(true, () -> {
                Thread helper = new Thread(() -> HappensBefore.release(shared));
                HappensBefore.fork(helper);
                helper.start();
                join(helper);
                HappensBefore.join(helper);
                HappensBefore.release(shared);
            });
            HappensBefore.acquire(shared);
            if (i == 0) {
                afterOne = HappensBefore.current().size();
            }
        }

        assertGrewByLessThan(2 * perRun, afterOne);
    }

    @Test
    @DisplayName("a thread that ends while a run lasts keeps its entry")
    void aThreadThatEndsInsideTheRunIsRemembered() throws InterruptedException {
        Object lock = new Object();
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch goOn = new CountDownLatch(1);
        Thread pooled = new Thread(() -> {
            HappensBefore.release(new Object()); // it has a clock before the run begins
            running.countDown();
            await(goOn);
            HappensBefore.release(lock);
        });
        pooled.start();
        running.await();
        Runnable runEnded = HappensBefore.runStarted();
        try {
            goOn.countDown();
            pooled.join();
            HappensBefore.acquire(lock);

            assertTrue(HappensBefore.current().countOf(pooled.threadId()) > 0, "what it did comes before");
        } finally {
            runEnded.run();
        }
    }

    @Test
    @DisplayName("so does one that was made before the run and first synchronized inside it")
    void aThreadWithALateClockIsRemembered() throws InterruptedException {
        Object lock = new Object();
        Thread made = new Thread(() -> HappensBefore.release(lock));
        Runnable runEnded = HappensBefore.runStarted();
        try {
            made.start();
            made.join();
            HappensBefore.acquire(lock);

            assertTrue(HappensBefore.current().countOf(made.threadId()) > 0, "what it did comes before");
        } finally {
            runEnded.run();
        }
    }

    @Test
    @DisplayName("while two runs overlap, what the earlier one may still pair is kept")
    void theEarlierOfTwoRunsDecides() throws InterruptedException {
        Object before = new Object();
        Object between = new Object();
        Thread endedBefore = released(before);
        Runnable earlierEnded = HappensBefore.runStarted();
        Runnable laterEnded = null;
        try {
            Thread endedBetween = released(between);
            laterEnded = HappensBefore.runStarted();
            HappensBefore.acquire(before);
            HappensBefore.acquire(between);
            assertEquals(0, HappensBefore.current().countOf(endedBefore.threadId()), "neither run knew it");
            assertTrue(HappensBefore.current().countOf(endedBetween.threadId()) > 0, "it ended inside the earlier run");

            earlierEnded.run();
            earlierEnded = null;
            Object news = new Object();
            Thread last = released(news);
            HappensBefore.acquire(news); // a clock drops entries when it learns something
            assertTrue(HappensBefore.current().countOf(last.threadId()) > 0, "it ran inside the later one");
            assertEquals(0, HappensBefore.current().countOf(endedBetween.threadId()), "only the later run is left");
        } finally {
            if (earlierEnded != null) {
                earlierEnded.run();
            }
            if (laterEnded != null) {
                laterEnded.run();
            }
        }
    }

    @Test
    @DisplayName("a thread keeps its own entry through a run it is older than")
    void theCallerKeepsItself() {
        long own = Thread.currentThread().threadId();
        HappensBefore.release(new Object());
        int count = HappensBefore.current().countOf(own);
        Runnable runEnded = HappensBefore.runStarted();
        try {
            assertTrue(HappensBefore.current().countOf(own) >= count, "its own history goes on");
        } finally {
            runEnded.run();
        }
    }

    /** Compared with its width after one run: threads other tests of this JVM left running keep their entries. */
    private static void assertGrewByLessThan(int entries, int afterOne) {
        int width = HappensBefore.current().size();
        assertTrue(width < afterOne + entries, "one run left " + afterOne + " entries, and the last one " + width);
    }

    /** {@return a thread that released through {@code sync} and has ended} */
    private static Thread released(Object sync) throws InterruptedException {
        Thread thread = new Thread(() -> HappensBefore.release(sync));
        thread.start();
        thread.join();
        return thread;
    }

    private static void run(boolean virtual, Runnable body) throws Throwable {
        AsyncTestRunner.run(AsyncTestConfig.builder().threads(THREADS).invocations(3).useVirtualThreads(virtual)
                .licenseMockMode(true).build(), body::run);
    }

    private static void join(Thread thread) {
        try {
            thread.join();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
