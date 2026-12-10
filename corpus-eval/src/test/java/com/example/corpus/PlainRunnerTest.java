package com.example.corpus;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The plain runner must report what a body threw, as a user's own threaded test would, so the
 * usefulness comparison (#1936) reads a check that failed as caught and not as a timeout.
 */
class PlainRunnerTest {

    /** A peer that reaches its meeting after another worker failed must not wait out the round. */
    @Test
    void aFailureBeforeAPeerReachesItsMeetingIsReportedAtOnce() {
        AtomicInteger arrivals = new AtomicInteger();
        long started = System.nanoTime();
        AssertionError thrown = assertThrows(AssertionError.class, () -> LibraryDefectRuns.plain(2, 1, 20_000, () -> {
            if (arrivals.getAndIncrement() == 0) {
                throw new AssertionError("the check failed");
            }
            Thread.sleep(300);
            LibraryDefectRuns.meet();
        }));
        long millis = (System.nanoTime() - started) / 1_000_000;
        assertEquals("the check failed", thrown.getMessage());
        assertTrue(millis < 10_000, "the late peer waited " + millis + " ms for a worker that had failed");
    }

    /** A round that times out still reports the failure a worker recorded before it. */
    @Test
    void aTimedOutRoundKeepsTheFailureAWorkerRecorded() {
        AtomicInteger arrivals = new AtomicInteger();
        AssertionError thrown = assertThrows(AssertionError.class, () -> LibraryDefectRuns.plain(2, 1, 500, () -> {
            if (arrivals.getAndIncrement() == 0) {
                throw new AssertionError("the check failed");
            }
            Thread.sleep(10_000);
        }));
        assertEquals("the check failed", thrown.getMessage());
        assertInstanceOf(TimeoutException.class, thrown.getSuppressed()[0]);
    }
}
