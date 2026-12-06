package com.example;

import se.deversity.asynctest.AsyncTest;

/** Requests answered around the retry timer, cancelled in their first callback. No assertion. */
class CancelTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 250_000)
    void cancelOnFirstCallback() throws Exception {
        System.out.println("RESULT " + Cancel.run(99, 102, 20000));
    }
}
