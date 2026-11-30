package com.example;

import se.deversity.asynctest.AsyncTest;
import org.junit.jupiter.api.BeforeEach;

/** do-while around wait() with no precheck and no try/catch. */
class E11BareDoWhileWaitTest {
    static final class Entry {
        private boolean processing;
        void waitForProcessing() throws InterruptedException {
            if (!processing) {
                return;
            }
            do {
                wait();
            } while (processing);
        }
        void start() { processing = true; }
        void done() { processing = false; notifyAll(); }
    }
    private Entry entry;
    @BeforeEach void setUp() { entry = new Entry(); }
    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void processOneAtATime() throws InterruptedException {
        synchronized (entry) {
            entry.waitForProcessing();
            entry.start();
        }
        Thread.sleep(1);
        synchronized (entry) {
            entry.done();
        }
    }
}
