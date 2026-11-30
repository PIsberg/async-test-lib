package com.example;

import se.deversity.asynctest.AsyncTest;
import org.junit.jupiter.api.BeforeEach;
import java.util.concurrent.atomic.AtomicInteger;

class E1AtomicOnlyTest {
    private AtomicInteger counter;
    @BeforeEach void setUp() { counter = new AtomicInteger(); }
    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void incrementOnly() { counter.incrementAndGet(); }
}
