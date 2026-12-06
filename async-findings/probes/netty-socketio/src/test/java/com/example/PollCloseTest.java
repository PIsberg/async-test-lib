package com.example;

import se.deversity.asynctest.AsyncTest;

/** The waiting poll that a close never answers, with no assertion, to see what the library says on its own. */
class PollCloseTest {
    @AsyncTest(threads = 2, invocations = 1, detectAll = true, timeoutMs = 90_000)
    void closeWithAPollWaiting() throws Exception {
        System.out.println("POLLING " + PollClose.run());
    }
}
