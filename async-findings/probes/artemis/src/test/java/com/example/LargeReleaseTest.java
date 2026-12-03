package com.example;

import java.util.concurrent.Semaphore;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.DetectorType;

/**
 * No Artemis. Releasing many permits at once is how a gate is thrown open on close
 * (Artemis ClientProducerCreditsImpl.close releases Integer.MAX_VALUE / 2).
 */
class LargeReleaseTest {
    static void openForGood(int permits) {
        long start = System.nanoTime();
        new Semaphore(0).release(permits);
        System.out.println("PROBE release(" + permits + ") took " + (System.nanoTime() - start) / 1_000_000 + " ms");
    }

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 20000)
    void thousand() {
        openForGood(1_000);
    }

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 20000)
    void million() {
        openForGood(1_000_000);
    }

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 20000)
    void tenMillion() {
        openForGood(10_000_000);
    }

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 20000)
    void halfOfMaxValue() {
        openForGood(Integer.MAX_VALUE / 2);
    }

    @AsyncTest(threads = 2, invocations = 1, detectAll = true, excludes = DetectorType.SEMAPHORE, timeoutMs = 20000)
    void halfOfMaxValueWithoutTheSemaphoreDetector() {
        openForGood(Integer.MAX_VALUE / 2);
    }
}
