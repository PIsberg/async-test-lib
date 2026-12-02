package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.commons.io.IOUtils;
import org.apache.commons.io.input.CountingInputStream;
import org.apache.commons.io.output.ByteArrayOutputStream;
import org.apache.commons.io.output.CountingOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import se.deversity.asynctest.AsyncTest;

/** Shared counting streams and the io ByteArrayOutputStream (documented synchronized): the byte count and size must be exact. */
class IoCountingProbeTest {
    static final int LEN = 37;
    CountingOutputStream counting;
    ByteArrayOutputStream sink;
    CountingInputStream countingIn;
    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger errors = new AtomicInteger();
    final AtomicInteger readTotal = new AtomicInteger();

    @BeforeEach
    void setUp() {
        sink = new ByteArrayOutputStream();
        counting = new CountingOutputStream(sink);
        countingIn = new CountingInputStream(new ByteArrayInputStream(new byte[LEN * 3000]));
    }

    @AfterEach
    void check() {
        int n = bodies.get();
        System.out.println("PROBE bodies=" + n + " outCount=" + counting.getByteCount() + " sinkSize=" + sink.size()
                + " inCount=" + countingIn.getByteCount() + " readTotal=" + readTotal + " errors=" + errors);
        assertEquals(0, errors.get(), "a stream call threw");
        assertEquals((long) n * LEN, counting.getByteCount(), "CountingOutputStream lost a count");
        assertEquals(n * LEN, sink.size(), "ByteArrayOutputStream lost bytes");
        assertEquals((long) readTotal.get(), countingIn.getByteCount(), "CountingInputStream count differs from bytes actually read");
    }

    @AsyncTest(threads = 6, invocations = 400, detectAll = true, timeoutMs = 300_000)
    void body() {
        bodies.incrementAndGet();
        try {
            counting.write(new byte[LEN]);
            byte[] buf = new byte[LEN];
            int r = countingIn.read(buf);
            if (r > 0) readTotal.addAndGet(r);
        } catch (IOException e) {
            errors.incrementAndGet();
            if (errors.get() < 4) System.out.println("PROBE error " + e);
        }
    }
}
