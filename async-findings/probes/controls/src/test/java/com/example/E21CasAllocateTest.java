package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** HttpCore 5.5 LaxConnPool.PerRoutePool shape: CAS-retry allocate up to a max, decrementAndGet to free. */
class E21CasAllocateTest {
    static final class Allocator {
        private final AtomicInteger allocated = new AtomicInteger();
        private final int max = 2;

        boolean allocate() {
            int prev;
            int next;
            do {
                prev = allocated.get();
                next = (prev < max) ? prev + 1 : prev;
            } while (!allocated.compareAndSet(prev, next));
            return prev < next;
        }

        void free() {
            allocated.decrementAndGet();
        }
    }

    private Allocator allocator;

    @BeforeEach void setUp() { allocator = new Allocator(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void allocateAndFree() {
        if (allocator.allocate()) {
            Thread.onSpinWait();
            allocator.free();
        }
    }
}
