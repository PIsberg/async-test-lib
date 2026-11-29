package com.example;

import se.deversity.asynctest.AsyncTest;
import org.junit.jupiter.api.BeforeEach;

/** cache2k 2.6.1 Entry.waitForProcessing shape: while. */
class E10WhileWaitTest {
    static final class Entry {
        private boolean processing;

        boolean isProcessing() { return processing; }

        void startProcessing() { processing = true; }

        void processingDone() {
            processing = false;
            notifyAll();
        }

        void waitForProcessing() {
            boolean interrupt = false;
            while (isProcessing()) {
                try {
                    wait();
                } catch (InterruptedException ignore) {
                    interrupt = true;
                }
            }
            if (interrupt) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private Entry entry;

    @BeforeEach void setUp() { entry = new Entry(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void processOneAtATime() throws InterruptedException {
        synchronized (entry) {
            entry.waitForProcessing();
            entry.startProcessing();
        }
        Thread.sleep(1);
        synchronized (entry) {
            entry.processingDone();
        }
    }
}
