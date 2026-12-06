package com.example;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.arrow.memory.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Shared root allocator with a limit: a refused oversize request must not make a fitting request fail. */
class AllocatorTest {
    static RootAllocator root; static ArrowBuf held;
    static final AtomicInteger seq = new AtomicInteger();
    static final AtomicLong refused = new AtomicLong(), fitOk = new AtomicLong(), spurious = new AtomicLong();

    @BeforeAll static void start() { root = new RootAllocator(1000); held = root.buffer(100); }

    @AsyncTest(threads = 4, invocations = 4000, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void limitRace() {
        if (seq.getAndIncrement() % 4 == 0) {
            try { root.buffer(1000).close(); } catch (OutOfMemoryException e) { refused.incrementAndGet(); }
        } else {
            try { root.buffer(64).close(); fitOk.incrementAndGet(); } catch (OutOfMemoryException e) { spurious.incrementAndGet(); }
        }
    }

    @AsyncTest(threads = 8, invocations = 2000, detectAll = true, timeoutMs = 120_000, useVirtualThreads = false)
    void sharedRefcount() {
        var rm = held.getReferenceManager(); rm.retain(); rm.release();
    }

    @AfterAll static void report() {
        held.close(); root.close();
        System.out.println("RESULT legitimateRefusals=" + refused + " fitOk=" + fitOk + " SPURIOUS=" + spurious);
    }
}
