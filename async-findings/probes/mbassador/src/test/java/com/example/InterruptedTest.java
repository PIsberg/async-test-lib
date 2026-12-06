package com.example;

import se.deversity.asynctest.AsyncTest;

/** A handler that restores the interrupt flag, then more async messages. No assertion. */
class InterruptedTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 60_000)
    void handlerRestoresTheFlag() throws Exception {
        System.out.println("RESULT " + Interrupted.run(true));
    }
}
