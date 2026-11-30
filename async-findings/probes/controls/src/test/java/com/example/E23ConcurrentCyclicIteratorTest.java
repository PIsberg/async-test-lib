package com.example;

import java.util.Iterator;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Vert.x 5.2.3 ConcurrentCyclicSequence shape: an Iterator whose next() is a lock-free round-robin, built to be shared. */
class E23ConcurrentCyclicIteratorTest {
    static final class Cyclic implements Iterator<String> {
        private final AtomicInteger pos = new AtomicInteger();
        private final String[] elements = {"a", "b", "c"};
        @Override public boolean hasNext() { return true; }
        @Override public String next() { return elements[Math.floorMod(pos.getAndIncrement(), elements.length)]; }
    }

    private Iterator<String> handlers;

    @BeforeEach void setUp() { handlers = new Cyclic(); }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true)
    void pick() {
        handlers.next();
    }
}
