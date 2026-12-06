package com.example;

import se.deversity.asynctest.AsyncTest;

/** Four asynchronous GETs; no assertion. */
class AsyncGetTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 60_000)
    void fourAsyncGets() throws Exception {
        System.out.println("RESULT " + Async.run());
    }
}
