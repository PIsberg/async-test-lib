package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import okio.*;

/** (1) Pipe: one writer, one reader, small buffer; bytes must arrive intact. (2) AsyncTimeout: N threads time a sleep that is either 0 ms or 80 ms against a 30 ms timeout; exit() must report a timeout iff the sleep was long. */
public final class Pipes {
    public static void main(String[] args) throws Exception {
        int threads = Integer.getInteger("threads", 16), per = Integer.getInteger("per", 400);
        // (1) pipes
        long pipeBad = 0, pipeOk = 0;
        for (int r = 0; r < Integer.getInteger("pipes", 200); r++) {
            var pipe = new Pipe(1 + ThreadLocalRandom.current().nextInt(4096));
            var data = new byte[200_000]; new Random(r).nextBytes(data);
            var w = new Thread(() -> { try (var sink = Okio.buffer(pipe.sink())) { int off = 0; var rnd = ThreadLocalRandom.current(); while (off < data.length) { int n = Math.min(data.length - off, 1 + rnd.nextInt(9000)); sink.write(data, off, n); off += n; } } catch (Exception e) { e.printStackTrace(); } });
            w.start();
            byte[] got; try (var src = Okio.buffer(pipe.source())) { got = src.readByteArray(); }
            w.join();
            if (Arrays.equals(got, data)) pipeOk++; else pipeBad++;
        }
        // (2) async timeout
        var wrongFire = new LongAdder(); var missed = new LongAdder(); var right = new LongAdder(); var errors = new ConcurrentHashMap<String, LongAdder>();
        var pool = Executors.newFixedThreadPool(threads); var done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) pool.execute(() -> {
            try {
                var at = new AsyncTimeout() { protected void timedOut() { } };
                at.timeout(30, TimeUnit.MILLISECONDS);
                for (int i = 0; i < per; i++) {
                    boolean slow = ThreadLocalRandom.current().nextInt(4) == 0;
                    at.enter();
                    try { if (slow) Thread.sleep(80); } catch (InterruptedException e) { }
                    boolean fired = at.exit();
                    if (fired == slow) right.increment(); else if (fired) wrongFire.increment(); else missed.increment();
                }
            } catch (Throwable e) { errors.computeIfAbsent(e.getClass().getSimpleName() + ": " + e.getMessage(), k -> new LongAdder()).increment(); }
            finally { done.countDown(); }
        });
        done.await(240, TimeUnit.SECONDS);
        var err = new TreeMap<String, Long>(); errors.forEach((k, v) -> err.put(k, v.sum()));
        System.out.println("RESULT pipes intact " + pipeOk + " of " + (pipeOk + pipeBad) + "; async timeout (" + threads + " threads x " + per + "): right " + right + ", fired on a fast op " + wrongFire + ", missed on a slow op " + missed + ", errors " + err);
        System.exit(0);
    }
}
