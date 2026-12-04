package com.example;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import se.deversity.asynctest.AsyncTest;

/**
 * Minimal case for the InterruptMonitor report on AbstractPlacementDriverClient.getLeader: the handler hands
 * the exception to a helper that always throws it, the idiom of SOFAJRaft's ThrowUtil.throwException.
 * No interrupt is ever sent and nothing is swallowed.
 */
class SneakyRethrowTest {
    static void throwException(Throwable t) {
        SneakyRethrowTest.<RuntimeException>raise(t);
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> void raise(Throwable t) throws E {
        throw (E) t;
    }

    static void viaHelper(CountDownLatch latch) {
        try {
            latch.await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throwException(e);
        }
    }

    static void direct(CountDownLatch latch) throws InterruptedException {
        try {
            latch.await(1, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            throw e;
        }
    }

    @AsyncTest(threads = 2, invocations = 5)
    void handledByARethrowingHelper() throws InterruptedException {
        viaHelper(new CountDownLatch(1));
        direct(new CountDownLatch(1));
    }
}
