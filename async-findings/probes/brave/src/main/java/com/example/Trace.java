package com.example;

import brave.Span;
import brave.Tracer;
import brave.Tracing;
import brave.handler.MutableSpan;
import brave.handler.SpanHandler;
import brave.propagation.TraceContext;
import brave.propagation.ThreadLocalCurrentTraceContext;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Threads start a root span and children (some finished from another thread, some finished twice concurrently); the handler must see each span once with the right parent and name. */
public final class Trace {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 3000);
        var reported = new ConcurrentHashMap<String, LongAdder>(); var wrongParent = new LongAdder();
        var parents = new ConcurrentHashMap<String, String>();
        SpanHandler h = new SpanHandler() {
            public boolean end(TraceContext c, MutableSpan s, Cause cause) {
                if (cause == Cause.FINISHED || cause == Cause.FLUSHED) {
                    reported.computeIfAbsent(c.traceIdString() + "/" + c.spanIdString() + "/" + s.name(), k -> new LongAdder()).increment();
                    var exp = parents.get(c.spanIdString());
                    if (exp != null && !exp.equals(s.parentId() == null ? "" : s.parentId())) wrongParent.increment();
                }
                return true;
            }
        };
        var tracing = Tracing.newBuilder().currentTraceContext(ThreadLocalCurrentTraceContext.newBuilder().build()).addSpanHandler(h).build();
        Tracer tracer = tracing.tracer();
        var pool = Executors.newFixedThreadPool(threads); var fin = Executors.newFixedThreadPool(4);
        var done = new CountDownLatch(threads); var started = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        var root = tracer.newTrace().name("r" + id + "_" + i).start();
                        parents.put(root.context().spanIdString(), "");
                        var child = tracer.newChild(root.context()).name("c" + id + "_" + i).start();
                        parents.put(child.context().spanIdString(), root.context().spanIdString());
                        started.add(2);
                        var latch = new CountDownLatch(2);
                        Runnable f = () -> { try { child.finish(); } finally { latch.countDown(); } };
                        fin.execute(f); fin.execute(f);          // concurrent double finish
                        latch.await();
                        root.finish();
                    }
                } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + e.getMessage(), k -> new LongAdder()).increment(); }
                finally { done.countDown(); }
            });
        }
        done.await(240, TimeUnit.SECONDS);
        long once = 0, twice = 0, missing = started.sum() - reported.size();
        for (var v : reported.values()) { if (v.sum() == 1) once++; else twice++; }
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT " + threads + " threads x " + per + ": spans started " + started + ", reported once " + once + ", reported more than once " + twice + ", never reported " + missing + ", wrong parent " + wrongParent + ", errors " + err);
        tracing.close(); System.exit(0);
    }
}
