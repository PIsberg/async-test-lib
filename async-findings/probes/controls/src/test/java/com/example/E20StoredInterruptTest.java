package com.example;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import se.deversity.asynctest.AsyncTest;

/** tomcat-jdbc FairBlockingQueue.poll shape: the catch stores the InterruptedException, the code after it restores or rethrows. */
class E20StoredInterruptTest {
    static boolean awaitOrRestore(CountDownLatch latch) throws InterruptedException {
        InterruptedException interrupted = null;
        boolean done = false;
        try {
            done = latch.await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ix) {
            interrupted = ix;
        }
        if (interrupted != null) {
            if (done) {
                Thread.currentThread().interrupt();
            } else {
                throw interrupted;
            }
        }
        return done;
    }

    @AsyncTest(threads = 2, invocations = 20, detectAll = true)
    void await() throws InterruptedException {
        awaitOrRestore(new CountDownLatch(1));
    }
}
