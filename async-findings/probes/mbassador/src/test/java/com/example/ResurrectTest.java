package com.example;

import se.deversity.asynctest.AsyncTest;

/** The unsubscribe sequence with no assertion, to see what the library says on its own. */
class ResurrectTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 60_000)
    void unsubscribeDuringCleanup() throws Exception {
        System.out.println("RESULT " + Resurrect.run(true));
    }
}
