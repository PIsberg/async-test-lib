package com.example;

import brave.Tracing;
import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** One span, K threads each add a distinct tag and annotation, then finish; the handler must see all K tags. */
public final class Tags {
    public static void main(String[] args) throws Exception {
        int k = Integer.getInteger("k", 16), spans = Integer.getInteger("spans", 3000);
        var lost = new LongAdder(); var missingSpans = new LongAdder(); var dupAnn = new LongAdder(); var seen = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        SpanHandler h = new SpanHandler() { public boolean end(TraceContext c, MutableSpan s, Cause cause) {
            seen.increment(); int n = 0; for (int i = 0; i < s.tagCount(); i++) n++;
            if (n != k) lost.add(k - n);
            if (s.annotationCount() != k) dupAnn.add(Math.abs(k - s.annotationCount()));
            return true; } };
        var tracing = Tracing.newBuilder().addSpanHandler(h).build();
        var tracer = tracing.tracer(); var pool = Executors.newFixedThreadPool(k);
        for (int s = 0; s < spans; s++) {
            var span = tracer.newTrace().name("s").start();
            var go = new CyclicBarrier(k); var done = new CountDownLatch(k);
            for (int i = 0; i < k; i++) { final int id = i; pool.execute(() -> { try { go.await(); span.tag("t" + id, "v"); span.annotate("a" + id); } catch (Throwable e) { errors.computeIfAbsent(e.toString(), x -> new LongAdder()).increment(); } finally { done.countDown(); } }); }
            done.await(); span.finish();
        }
        var err = new TreeMap<String, Long>(); errors.forEach((a, v) -> err.put(a, v.sum()));
        System.out.println("RESULT " + k + " threads tagging one span, " + spans + " spans: reported " + seen + ", tags lost " + lost + ", annotation count off by " + dupAnn + ", errors " + err);
        tracing.close(); System.exit(0);
    }
}
