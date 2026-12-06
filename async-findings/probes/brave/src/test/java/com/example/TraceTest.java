package com.example;

import brave.Tracer;
import brave.Tracing;
import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterAll;
import se.deversity.asynctest.AsyncTest;

/** Eight workers start a root and a child span on one Tracing and finish both; the handler counts reports. */
class TraceTest {
    static final AtomicLong reported = new AtomicLong(), started = new AtomicLong();
    static final Tracing tracing = Tracing.newBuilder().addSpanHandler(new SpanHandler() {
        public boolean end(TraceContext c, MutableSpan s, Cause cause) { reported.incrementAndGet(); return true; } }).build();
    static final Tracer tracer = tracing.tracer();

    @AsyncTest(threads = 8, invocations = 5000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void spans() {
        var root = tracer.newTrace().name("r").start();
        var child = tracer.newChild(root.context()).name("c").start();
        started.addAndGet(2);
        child.tag("k", "v").finish();
        root.finish();
    }

    @AfterAll
    static void report() { System.out.println("RESULT started=" + started + " reported=" + reported); tracing.close(); }
}
