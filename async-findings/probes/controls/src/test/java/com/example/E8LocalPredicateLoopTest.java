package com.example;

import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class E8LocalPredicateLoopTest {
    static final class Gate {
        private final Object lock = new Object();
        private int permits;
        Gate(int p) { permits = p; }

        // Same shape as GenericObjectPool.create(): the loop predicate is a local,
        // assigned under the monitor inside the loop, and wait() sits in the synchronized block.
        boolean acquire() throws InterruptedException {
            Boolean granted = null;
            while (granted == null) {
                synchronized (lock) {
                    if (permits == 0) {
                        lock.wait(50);
                    } else {
                        permits--;
                        granted = Boolean.TRUE;
                    }
                }
            }
            return granted;
        }

        void release() {
            synchronized (lock) {
                permits++;
                lock.notifyAll();
            }
        }
    }
    private Gate gate;
    @BeforeEach void setUp() { gate = new Gate(1); }
    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void acquireRelease() throws InterruptedException {
        gate.acquire();
        try {
            Thread.sleep(1);
        } finally {
            gate.release();
        }
    }
}
