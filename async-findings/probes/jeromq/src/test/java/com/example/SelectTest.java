package com.example;

import java.nio.channels.Selector;
import se.deversity.asynctest.AsyncTest;

/** Control for the livelock line on TeardownTest: one thread asleep in select() with nothing ever to wake it. */
class SelectTest {
    @AsyncTest(threads = 1, invocations = 1, detectAll = true, timeoutMs = 10_000)
    void blockedInSelect() throws Exception {
        try (var selector = Selector.open()) {
            selector.select();
        }
    }
}
