package com.example;

import zipkin2.reporter.AsyncReporter;
import zipkin2.reporter.BytesMessageSender;
import zipkin2.reporter.Encoding;
import zipkin2.codec.SpanBytesEncoder;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import zipkin2.Span;

/** N threads report M spans to an AsyncReporter with an in-memory sender; then flush()/close(); delivered must equal reported. */
public final class Report {
    public static final class Sink implements BytesMessageSender {
        public final Set<String> seen = ConcurrentHashMap.newKeySet();
        public final LongAdder spans = new LongAdder(); final LongAdder batches = new LongAdder();
        final long delayMs;
        public Sink(long delayMs) { this.delayMs = delayMs; }
        public Encoding encoding() { return Encoding.JSON; }
        public int messageMaxBytes() { return 500_000; }
        public int messageSizeInBytes(List<byte[]> encodedSpans) { return Encoding.JSON.listSizeInBytes(encodedSpans); }
        public int messageSizeInBytes(int encodedSizeInBytes) { return Encoding.JSON.listSizeInBytes(encodedSizeInBytes); }
        public void send(List<byte[]> encodedSpans) throws IOException {
            if (delayMs > 0) try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            batches.increment();
            for (byte[] b : encodedSpans) { spans.increment(); seen.add(new String(b, java.nio.charset.StandardCharsets.UTF_8)); }
        }
        public void close() { }
    }

    public static final zipkin2.reporter.BytesEncoder<Span> ENC = new zipkin2.reporter.BytesEncoder<Span>() {
        public Encoding encoding() { return Encoding.JSON; }
        public int sizeInBytes(Span s) { return SpanBytesEncoder.JSON_V2.sizeInBytes(s); }
        public byte[] encode(Span s) { return SpanBytesEncoder.JSON_V2.encode(s); }
    };

    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 3000);
        var sink = new Sink(Long.getLong("delay", 0));
        var reporter = AsyncReporter.builder(sink).queuedMaxSpans(1_000_000).messageTimeout(Long.getLong("timeout", 50), TimeUnit.MILLISECONDS).build(ENC);
        var pool = Executors.newFixedThreadPool(threads);
        var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int id = t;
            pool.execute(() -> { try { for (int i = 0; i < per; i++) reporter.report(Span.newBuilder().traceId("1").id(String.format("%04x%012x", id, i)).name("s").build()); } finally { done.countDown(); } });
        }
        done.await(120, TimeUnit.SECONDS);
        var how = System.getProperty("end", "close");
        if (how.equals("flush")) reporter.flush();
        reporter.close();
        long reported = (long) threads * per;
        System.out.println("RESULT end=" + how + " " + threads + " threads x " + per + " spans, sender delay " + sink.delayMs + " ms: delivered " + sink.spans + " of " + reported + " in " + sink.batches + " batches, distinct " + sink.seen.size());
        System.exit(0);
    }
}
