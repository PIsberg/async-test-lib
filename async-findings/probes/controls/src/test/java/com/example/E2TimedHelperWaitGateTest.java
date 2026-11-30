package com.example;

import se.deversity.asynctest.AsyncTest;
import org.junit.jupiter.api.BeforeEach;

class E2TimedHelperWaitGateTest {
    static final class Gate {
        private final Object lock = new Object();
        private int permits;
        Gate(int p) { permits = p; }
        void acquire() throws InterruptedException {
            synchronized (lock) {
                while (permits == 0) {
                    park(lock);
                }
                permits--;
            }
        }
        void release() {
            synchronized (lock) {
                permits++;
                lock.notifyAll();
            }
        }
        private static void park(Object monitor) throws InterruptedException {
            final java.time.Duration d = java.time.Duration.ofMillis(50);
            monitor.wait(d.toMillis(), d.getNano() % 1_000_000);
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
