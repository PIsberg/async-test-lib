package com.example;

import java.util.concurrent.RejectedExecutionException;
import se.deversity.asynctest.AsyncTest;

/** No third-party code. Every catch below hands the interrupt on, wrapped. None swallows it. */
class WrappedInterruptTest {
    static volatile boolean wait = true;

    static void alone() {
        try {
            if (wait) Thread.sleep(1);
        } catch (InterruptedException e) {          // ALONE
            throw new IllegalStateException(e);
        }
    }

    static void insideAnUnrelatedTry() {
        try {
            try {
                if (wait) Thread.sleep(1);
            } catch (InterruptedException e) {      // NESTED
                throw new IllegalStateException(e);
            }
        } catch (RejectedExecutionException ignored) {
        }
    }

    static void insideATryFinally() {
        try {
            try {
                if (wait) Thread.sleep(1);
            } catch (InterruptedException e) {      // FINALLY
                throw new IllegalStateException(e);
            }
        } finally {
            wait = true;
        }
    }

    @AsyncTest(threads = 4, invocations = 10, detectAll = true)
    void body() {
        alone();
        insideAnUnrelatedTry();
        insideATryFinally();
    }
}
