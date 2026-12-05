package com.example;

import quickfix.Message;
import se.deversity.asynctest.AsyncTest;

/** Controls for "written by N threads with no lock" on setters: every object here is used by one thread only. */
class SetterControlTest {
    static final class Holder {
        private int size;

        void setSize(int size) {
            this.size = size;
        }
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 60_000, useVirtualThreads = false)
    void aNewObjectPerCall() {
        new Holder().setSize(1);
    }

    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 60_000, useVirtualThreads = false)
    void aNewMessagePerCall() {
        Message m = Fix.order("x");
        m.toString();
    }
}
