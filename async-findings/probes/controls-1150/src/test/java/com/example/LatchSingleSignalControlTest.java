package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.CountDownLatch;
import se.deversity.asynctest.AsyncTest;

/** E42. The twin of E41 that signals once. */
class LatchSingleSignalControlTest {

    @AsyncTest(threads = 4, invocations = 5, detectAll = true)
    void signalDoneOnce() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        done.countDown();
        done.await();
        assertEquals(0, done.getCount());
    }
}
