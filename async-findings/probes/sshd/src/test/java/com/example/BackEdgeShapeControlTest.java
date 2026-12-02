package com.example;

import org.junit.jupiter.api.Nested;
import se.deversity.asynctest.AsyncTest;

/**
 * The shape of DefaultSshFuture.await0: a check before the loop, then for(;;) around wait with two
 * exits after it, the predicate and the deadline. Both nested classes are correct and differ only
 * in the order of the two exits, which decides the backward jump javac emits.
 */
class BackEdgeShapeControlTest {
    /** The await0 order: the backward jump tests the deadline. */
    @Nested
    class DeadlineLast {
        @AsyncTest(threads = 6, invocations = 20, detectAll = true)
        void body() throws InterruptedException {
            WaitShapeControlTest.Flag f = WaitShapeControlTest.signalledSoon();
            long end = System.currentTimeMillis() + 5_000;
            synchronized (f) {
                if (f.done) return;
                for (;;) {
                    f.wait(1000);
                    if (f.done) return;
                    if (System.currentTimeMillis() >= end) return;
                }
            }
        }
    }

    /** The twin: the backward jump tests the predicate. */
    @Nested
    class PredicateLast {
        @AsyncTest(threads = 6, invocations = 20, detectAll = true)
        void body() throws InterruptedException {
            WaitShapeControlTest.Flag f = WaitShapeControlTest.signalledSoon();
            long end = System.currentTimeMillis() + 5_000;
            synchronized (f) {
                if (f.done) return;
                for (;;) {
                    f.wait(1000);
                    if (System.currentTimeMillis() >= end) return;
                    if (f.done) return;
                }
            }
        }
    }
}
