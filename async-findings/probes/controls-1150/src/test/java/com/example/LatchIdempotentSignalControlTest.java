package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CountDownLatch;
import se.deversity.asynctest.AsyncTest;

/**
 * E41. A one-shot "done" latch signalled from both the success path and the finally block, which
 * CountDownLatch permits: countDown() at zero does nothing. The code is correct.
 */
class LatchIdempotentSignalControlTest {

    @AsyncTest(threads = 4, invocations = 5, detectAll = true)
    void signalDoneFromTwoPaths() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        try {
            done.countDown();   // the success path
        } finally {
            done.countDown();   // the safety net, for the paths that never got that far
        }
        done.await();
        assertEquals(0, done.getCount());
    }
}
