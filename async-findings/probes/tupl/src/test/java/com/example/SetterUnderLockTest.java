package com.example;

import java.util.concurrent.locks.ReentrantLock;
import se.deversity.asynctest.AsyncTest;

/** A setter called only while a ReentrantLock is held: a control for the "no lock" reports on Tupl's setters. */
class SetterUnderLockTest {
    static final class Offset {
        private int offset;

        void setOffset(int value) {
            offset = value;
        }
    }

    final ReentrantLock lock = new ReentrantLock();
    final Offset shared = new Offset();
    final Offset monitored = new Offset();

    /** The same under a synchronized block. */
    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 60_000, useVirtualThreads = false)
    void alwaysInTheMonitor() {
        synchronized (monitored) {
            monitored.setOffset(1);
        }
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 60_000, useVirtualThreads = false)
    void alwaysUnderTheLock() {
        lock.lock();
        try {
            shared.setOffset(1);
        } finally {
            lock.unlock();
        }
    }
}
