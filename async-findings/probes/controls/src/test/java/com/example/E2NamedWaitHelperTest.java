package com.example;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class E2NamedWaitHelperTest {
    static final class Gate {
        private final Object lock = new Object();
        private int permits;
        Gate(int p) { permits = p; }
        void acquire() throws InterruptedException {
            synchronized (lock) {
                while (permits == 0) {
                    wait(lock, Duration.ofMillis(50));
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
        void wait(final Object obj, final Duration duration) throws InterruptedException {
            if (!duration.isNegative()) {
                obj.wait(duration.toMillis(), duration.getNano() % 1_000_000);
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
