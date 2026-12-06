package com.example;

import se.deversity.asynctest.AsyncTest;

/** The stale-result sequence with no assertion, to see what the library says on its own. */
class StaleTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 60_000)
    void staleCallClosesTheBreaker() throws Exception {
        System.out.println("RESULT " + Stale.run(true));
    }
}
