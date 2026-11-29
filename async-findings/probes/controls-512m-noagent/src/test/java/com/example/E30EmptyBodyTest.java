package com.example;

import se.deversity.asynctest.AsyncTest;

/** Baseline: an empty body, same threads and invocations, 512 MB heap. */
class E30EmptyBodyTest {
    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 600_000)
    void nothing() {
    }
}
