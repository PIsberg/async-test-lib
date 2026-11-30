package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

class E5CasIncrementTest {
    private AtomicInteger counter;

    @BeforeEach
    void setUp() {
        counter = new AtomicInteger();
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void casRetryIncrement() {
        int old;
        do {
            old = counter.get();
        } while (!counter.compareAndSet(old, old + 1));
    }
}
