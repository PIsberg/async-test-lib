package com.example;

import java.nio.file.Files;
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicInteger;
import net.openhft.chronicle.queue.ChronicleQueue;
import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers append numbered messages, each through its own thread-local appender; a tailer then counts what arrived. */
class AppendTest {
    static ChronicleQueue q;
    static final AtomicInteger seq = new AtomicInteger();
    static final ThreadLocal<ExcerptAppender> ap = ThreadLocal.withInitial(() -> q.createAppender());

    @BeforeAll
    static void open() throws Exception { q = SingleChronicleQueueBuilder.single(Files.createTempDirectory("cqt").toString()).build(); }

    @AsyncTest(threads = 8, invocations = 5000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void append() {
        int n = seq.getAndIncrement();
        try (var dc = ap.get().writingDocument()) { dc.wire().write("s").int32(n); }
    }

    @AfterAll
    static void count() {
        var seen = new BitSet(); long read = 0, dup = 0;
        var t = q.createTailer();
        while (true) {
            try (var dc = t.readingDocument()) {
                if (!dc.isPresent()) break;
                int s = dc.wire().read("s").int32(); read++; if (seen.get(s)) dup++; seen.set(s);
            }
        }
        System.out.println("RESULT appended=" + seq + " read=" + read + " distinct=" + seen.cardinality() + " duplicate=" + dup);
        q.close();
    }
}
