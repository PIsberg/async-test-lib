package com.example;

import se.deversity.asynctest.AsyncTest;
import org.junit.jupiter.api.BeforeEach;

/** cache2k 2.6.1 Entry.waitForProcessing shape: do-while. */
class E9DoWhileWaitTest {
    static final class Entry {
        private boolean processing;

        boolean isProcessing() { return processing; }

        void startProcessing() { processing = true; }

        void processingDone() {
            processing = false;
            notifyAll();
        }

        void waitForProcessing() {
            if (!isProcessing()) {
                return;
            }
            boolean interrupt = false;
            do {
                try {
                    wait();
                } catch (InterruptedException ignore) {
                    interrupt = true;
                }
            } while (isProcessing());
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
