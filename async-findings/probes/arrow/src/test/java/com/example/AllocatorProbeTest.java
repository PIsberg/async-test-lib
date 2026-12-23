package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.OutOfMemoryException;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * A root allocator with a limit of 1000 bytes, 100 held. In every round one thread asks for 1000 bytes (always refused,
 * correctly) while three threads ask for 64 bytes, which always fit. None of the fitting requests may be refused.
 * Fails on 20.0.0.
 */
class AllocatorProbeTest {
    static RootAllocator root;
    static ArrowBuf held;
    static final AtomicInteger seq = new AtomicInteger();
    static final LongAdder refused = new LongAdder(), fitted = new LongAdder(), spurious = new LongAdder();

    @BeforeAll
    static void start() {
        root = new RootAllocator(1000);
        held = root.buffer(100);
    }

    @AsyncTest(threads = 4, invocations = 5_000, timeoutMs = 300_000, useVirtualThreads = false)
    void refusedRequestDoesNotStarveFittingOnes() {
        boolean oversize = seq.getAndIncrement() % 4 == 0;
        for (int i = 0; i < 50; i++) {
            if (oversize) {
                try {
                    root.buffer(1000).close();
                } catch (OutOfMemoryException expected) {
                    refused.increment();
                }
            } else {
                try {
                    root.buffer(64).close();
                    fitted.increment();
                } catch (OutOfMemoryException e) {
                    spurious.increment();
                }
            }
        }
    }

    @AfterAll
    static void verify() {
        held.close();
        root.close();
        System.out.println("RESULT oversize refused=" + refused + " fitting allocated=" + fitted + " fitting refused=" + spurious);
        assertEquals(0, spurious.sum(), "64-byte allocations refused while at most 292 of 1000 bytes were in use");
    }
}
