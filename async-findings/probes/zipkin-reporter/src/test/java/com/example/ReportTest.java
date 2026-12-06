package com.example;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;
import zipkin2.Span;
import zipkin2.reporter.AsyncReporter;

/** Eight workers report spans to one AsyncReporter; the flusher thread is given 3 s to send, then the counts are compared. */
class ReportTest {
    static final Report.Sink sink = new Report.Sink(0);
    static final AsyncReporter<Span> reporter = AsyncReporter.builder(sink).queuedMaxSpans(1_000_000).messageTimeout(50, TimeUnit.MILLISECONDS).build(Report.ENC);
    static final AtomicLong reported = new AtomicLong();

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void report() {
        reporter.report(Span.newBuilder().traceId("1").id(String.format("%016x", reported.incrementAndGet())).name("s").build());
    }

    @AfterAll
    static void result() throws Exception {
        Thread.sleep(3000);
        System.out.println("RESULT reported=" + reported + " delivered after 3 s=" + sink.spans + " distinct=" + sink.seen.size());
        reporter.close();
    }
}
