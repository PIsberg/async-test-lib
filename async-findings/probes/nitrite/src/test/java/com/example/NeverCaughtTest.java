package com.example;

import se.deversity.asynctest.AsyncTest;

/**
 * No Nitrite. A method with a catch of InterruptedException that cannot run: the guarded sleep is
 * behind a condition that is always false, so no InterruptedException exists anywhere in the run.
 */
class NeverCaughtTest {
    static volatile boolean clockWentBackwards = false;

    static synchronized long next() {
        if (clockWentBackwards) {
            try {
                Thread.sleep(1);
            } catch (InterruptedException ignore) {
            }
        }
        return System.nanoTime();
    }

    @AsyncTest(threads = 4, invocations = 20, detectAll = true)
    void body() {
        next();
    }
}
