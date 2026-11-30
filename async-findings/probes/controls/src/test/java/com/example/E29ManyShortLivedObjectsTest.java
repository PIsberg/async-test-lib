package com.example;

import se.deversity.asynctest.AsyncTest;

/**
 * Plain code, no sharing: each body creates 2000 short-lived objects, writes and reads one field on each, and a
 * StringBuilder per object, then drops them all. Nothing is shared between threads, so nothing should be tracked
 * beyond the body.
 */
class E29ManyShortLivedObjectsTest {
    static final class Holder {
        int value;
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 600_000)
    void churn() {
        long sum = 0;
        for (int i = 0; i < 2000; i++) {
            Holder h = new Holder();
            h.value = i;
            sum += h.value;
            StringBuilder sb = new StringBuilder();
            sb.append(i);
            sum += sb.length();
        }
        if (sum == 42) System.out.println(sum);
    }
}
