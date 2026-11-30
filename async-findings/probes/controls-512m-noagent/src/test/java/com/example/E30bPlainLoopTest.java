package com.example;

import se.deversity.asynctest.AsyncTest;

/** Plain allocation without StringBuilder or fields: 2000 Integer boxes per body, 512 MB heap, no agent. */
class E30bPlainLoopTest {
    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 600_000)
    void churn() {
        long sum = 0;
        for (int i = 0; i < 2000; i++) {
            Integer boxed = Integer.valueOf(i + 1_000_000);
            sum += boxed;
        }
        if (sum == 42) System.out.println(sum);
    }
}
