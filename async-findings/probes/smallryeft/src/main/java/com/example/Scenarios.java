package com.example;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import org.eclipse.microprofile.faulttolerance.exceptions.*;

import io.smallrye.faulttolerance.api.*;

/** Agent-free scenarios against SmallRye Fault Tolerance standalone. Each returns a one-line result. */
public final class Scenarios {
    private Scenarios() {}

    static void sleepQuiet(long ms) { try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } }

    /** Sync bulkhead: running never exceeds limit; accepted + rejected == total; callbacks agree. */
    public static String bulkheadSync(int threads, int per, int limit) throws Exception {
        AtomicInteger running = new AtomicInteger(), max = new AtomicInteger();
        LongAdder acc = new LongAdder(), rej = new LongAdder(), fin = new LongAdder(), ran = new LongAdder();
        Guard g = Guard.create().withBulkhead().limit(limit).onAccepted(acc::increment).onRejected(rej::increment).onFinished(fin::increment).done().build();
        AtomicInteger rejected = new AtomicInteger(), ok = new AtomicInteger();
        run(threads, per, () -> {
            try {
                g.call(() -> {
                    int r = running.incrementAndGet();
                    max.accumulateAndGet(r, Math::max);
                    ran.increment();
                    Thread.onSpinWait();
                    running.decrementAndGet();
                    return 1;
                }, Integer.class);
                ok.incrementAndGet();
            } catch (BulkheadException e) { rejected.incrementAndGet(); }
        });
        long total = (long) threads * per;
        return "bulkheadSync total=" + total + " ok=" + ok + " rejected=" + rejected + " maxRunning=" + max + "/" + limit
                + " cbAccepted=" + acc + " cbRejected=" + rej + " cbFinished=" + fin
                + ((max.get() > limit || ok.get() + rejected.get() != total || acc.sum() != ok.get() || rej.sum() != rejected.get() || fin.sum() != ok.get()) ? "  VIOLATION" : "");
    }

    /** Async bulkhead with queue: concurrency bound, no permit leak, every accepted call completes. */
    public static String bulkheadAsync(int threads, int per, int limit, int queue, boolean syncQueueing, boolean cancel) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(syncQueueing ? limit + queue + 2 : 4);
        AtomicInteger running = new AtomicInteger(), max = new AtomicInteger();
        var b = TypedGuard.create(new jakarta.enterprise.util.TypeLiteral<CompletionStage<Integer>>() {}).withThreadOffload(true)
                .withThreadOffloadExecutor(Executors.newCachedThreadPool()).withBulkhead().limit(limit).queueSize(queue);
        if (syncQueueing) b = b.enableSynchronousQueueing();
        var g = b.done().build();
        AtomicInteger ok = new AtomicInteger(), rejected = new AtomicInteger(), cancelled = new AtomicInteger(), other = new AtomicInteger();
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        run(threads, per, () -> {
            try {
                CompletionStage<Integer> st = g.get(() -> {
                    int r = running.incrementAndGet();
                    max.accumulateAndGet(r, Math::max);
                    try {
                        Thread.sleep(0, 100_000 + ThreadLocalRandom.current().nextInt(900_000));
                        return CompletableFuture.completedFuture(1);
                    } catch (InterruptedException e) {
                        throw new CancellationException("interrupted");
                    } finally { running.decrementAndGet(); }
                });
                CompletableFuture<Integer> cf = st.toCompletableFuture();
                if (cancel && ThreadLocalRandom.current().nextInt(4) == 0) { cf.cancel(true); cancelled.incrementAndGet(); return; }
                cf.get(30, TimeUnit.SECONDS);
                ok.incrementAndGet();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof BulkheadException) rejected.incrementAndGet(); else other.incrementAndGet();
            } catch (CancellationException e) { cancelled.incrementAndGet();
            } catch (BulkheadException e) { rejected.incrementAndGet();
            } catch (java.util.concurrent.TimeoutException e) { other.addAndGet(1000000);
            } catch (Exception e) { other.incrementAndGet(); }
        });
        // quiesce, then every one of limit+queue concurrent calls must be accepted (no leaked permit)
        Thread.sleep(300);
        int cap = limit + queue;
        List<CompletableFuture<Integer>> fs = new ArrayList<>();
        int postRejected = 0;
        for (int i = 0; i < cap; i++) {
            try {
                fs.add(g.get(() -> { sleepQuiet(100); return CompletableFuture.completedFuture(1); }).toCompletableFuture());
            } catch (BulkheadException e) { postRejected++; }
        }
        for (var f : fs) { try { f.get(30, TimeUnit.SECONDS); } catch (ExecutionException e) { if (e.getCause() instanceof BulkheadException) postRejected++; } }
        return "bulkheadAsync sq=" + syncQueueing + " cancel=" + cancel + " ok=" + ok + " rejected=" + rejected + " cancelled=" + cancelled + " other=" + other
                + " maxRunning=" + max + "/" + limit + " postQuiesceRejected=" + postRejected + "/" + cap
                + ((max.get() > limit || postRejected > 0 || other.get() > 0) ? "  VIOLATION" : "");
    }

    /** Timeout vs completion race: outcome should be a value or TimeoutException, never InterruptedException, and no leaked flag. */
    public static String timeoutRace(int threads, int per, long timeoutMs, boolean offload) throws Exception {
        var gb = Guard.create().withTimeout().duration(timeoutMs, ChronoUnit.MILLIS).done();
        Guard g = gb.build();
        AtomicInteger ok = new AtomicInteger(), to = new AtomicInteger(), ie = new AtomicInteger(), other = new AtomicInteger(), leaked = new AtomicInteger(), actionInterrupted = new AtomicInteger();
        run(threads, per, () -> {
            long nanos = timeoutMs * 1_000_000L + ThreadLocalRandom.current().nextLong(-300_000, 300_000);
            try {
                g.call(() -> {
                    try { Thread.sleep(Duration.ofNanos(nanos)); } catch (InterruptedException e) { actionInterrupted.incrementAndGet(); throw e; }
                    return 1;
                }, Integer.class);
                ok.incrementAndGet();
            } catch (org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException e) { to.incrementAndGet();
            } catch (InterruptedException e) { ie.incrementAndGet();
            } catch (Throwable e) { other.incrementAndGet(); }
            if (Thread.currentThread().isInterrupted()) { leaked.incrementAndGet(); Thread.interrupted(); }
        });
        return "timeoutRace timeout=" + timeoutMs + "ms ok=" + ok + " TimeoutException=" + to + " InterruptedException=" + ie + " other=" + other + " flagLeakedToCaller=" + leaked
                + ((ie.get() > 0 || leaked.get() > 0) ? "  VIOLATION" : "");
    }

    /**
     * Timeout vs completion race with a CPU-bound action (it never consumes the interrupt): the action ends within
     * a few hundred microseconds of the timeout firing. With retries, a TimeoutException is retried; the call must end
     * with a value or the last failure, never with an InterruptedException the caller did not cause.
     */
    public static String timeoutSpinRace(int threads, int per, long timeoutMs, int retries, long jitterLowUs, long jitterHighUs) throws Exception {
        var b = Guard.create();
        if (retries > 0) b = b.withRetry().maxRetries(retries).delay(0, ChronoUnit.MILLIS).done();
        Guard g = b.withTimeout().duration(timeoutMs, ChronoUnit.MILLIS).done().build();
        AtomicInteger ok = new AtomicInteger(), to = new AtomicInteger(), ie = new AtomicInteger(), other = new AtomicInteger(), leaked = new AtomicInteger();
        LongAdder execs = new LongAdder();
        run(threads, per, () -> {
            long nanos = timeoutMs * 1_000_000L + 1000 * ThreadLocalRandom.current().nextLong(jitterLowUs, jitterHighUs);
            AtomicInteger attempt = new AtomicInteger();
            try {
                g.call(() -> {
                    execs.increment();
                    // first attempt races the timeout, retries return at once
                    if (attempt.getAndIncrement() == 0) { long end = System.nanoTime() + nanos; while (System.nanoTime() < end) { Thread.onSpinWait(); } }
                    return 1;
                }, Integer.class);
                ok.incrementAndGet();
            } catch (org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException e) { to.incrementAndGet();
            } catch (InterruptedException e) { if (ie.getAndIncrement() == 0) { System.out.println("first InterruptedException, top frames:"); for (int i = 0; i < Math.min(5, e.getStackTrace().length); i++) System.out.println("    at " + e.getStackTrace()[i]); }
            } catch (Throwable e) { other.incrementAndGet(); }
            if (Thread.currentThread().isInterrupted()) { leaked.incrementAndGet(); Thread.interrupted(); }
        });
        long calls = (long) threads * per;
        return "timeoutSpinRace timeout=" + timeoutMs + "ms retries=" + retries + " jitter=[" + jitterLowUs + "," + jitterHighUs + "]us calls=" + calls + " ok=" + ok + " TimeoutException=" + to + " InterruptedException=" + ie + " other=" + other
                + " flagLeakedToCaller=" + leaked + " actionExecutions=" + execs
                + ((ie.get() > 0 || leaked.get() > 0) ? "  VIOLATION" : "");
    }

    /** Rate limit: permitted never exceeds max * (windows elapsed + 1). */
    public static String rateLimit(RateLimitType type, int threads, int max, long windowMs, long runMs, long spacingMs) throws Exception {
        LongAdder permitted = new LongAdder(), rejected = new LongAdder(), ran = new LongAdder();
        var b = Guard.create().withRateLimit().limit(max).window(windowMs, ChronoUnit.MILLIS).type(type).onPermitted(permitted::increment).onRejected(rejected::increment);
        if (spacingMs > 0) b = b.minSpacing(spacingMs, ChronoUnit.MILLIS);
        Guard g = b.done().build();
        long end = System.nanoTime() + runMs * 1_000_000L, t0 = System.nanoTime();
        run(threads, 1, () -> {
            while (System.nanoTime() < end) {
                try { g.call(() -> { ran.increment(); return 1; }, Integer.class); } catch (RateLimitException e) { }
                catch (Exception e) { throw new RuntimeException(e); }
                Thread.onSpinWait();
            }
        });
        long windows = (System.nanoTime() - t0) / 1_000_000L / windowMs + 1;
        long bound = max * windows;
        return "rateLimit " + type + " max=" + max + "/" + windowMs + "ms spacing=" + spacingMs + " permitted=" + permitted + " ran=" + ran + " bound=" + bound
                + ((permitted.sum() > bound || ran.sum() != permitted.sum()) ? "  VIOLATION" : "");
    }

    /** Fixed window, min spacing: do calls rejected only for spacing consume permits? Single thread, deterministic. */
    public static String rateLimitSpacingConsumes() throws Exception {
        Guard g = Guard.create().withRateLimit().limit(3).window(10, ChronoUnit.SECONDS).minSpacing(100, ChronoUnit.MILLIS).type(RateLimitType.FIXED).done().build();
        int ran = 0; StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) { // 6 immediate calls: only the first can pass spacing
            try { g.call(() -> 1, Integer.class); ran++; sb.append('P'); } catch (RateLimitException e) { sb.append('R'); }
        }
        Thread.sleep(150);
        // after 150ms the spacing has long elapsed and only ONE invocation ran in this 10s window (limit is 3)
        try { g.call(() -> 1, Integer.class); ran++; sb.append(" then-after-150ms:P"); } catch (RateLimitException e) { sb.append(" then-after-150ms:R"); }
        return "rateLimitSpacingConsumes pattern=" + sb + " executed=" + ran + " (limit 3 per 10s, so 2 permits should be left)";
    }

    /** Fixed window starvation: caller polls every 60ms with minSpacing 100ms. */
    public static String rateLimitSpacingStarves(RateLimitType type) throws Exception {
        Guard g = Guard.create().withRateLimit().limit(1000).window(10, ChronoUnit.SECONDS).minSpacing(100, ChronoUnit.MILLIS).type(type).done().build();
        int ran = 0, n = 40;
        for (int i = 0; i < n; i++) {
            try { g.call(() -> 1, Integer.class); ran++; } catch (RateLimitException e) { }
            Thread.sleep(60);
        }
        return "rateLimitSpacingStarves " + type + " calls=" + n + " every 60ms, minSpacing=100ms, executed=" + ran + " (expected about " + (n * 60 / 100) + ")";
    }

    /** Async (CompletionStage) guard with retry + circuit breaker + timeout + bulkhead: nothing hangs, no permit leaks, outcomes are legal. */
    public static String asyncStack(int threads, int per, boolean offload, boolean cancel) throws Exception {
        return asyncStack(threads, per, offload, cancel, true, true);
    }

    public static String asyncStack(int threads, int per, boolean offload, boolean cancel, boolean useRetry, boolean useTimeout) throws Exception {
        ScheduledExecutorService sched = Executors.newScheduledThreadPool(2);
        AtomicInteger running = new AtomicInteger(), max = new AtomicInteger();
        var b = TypedGuard.create(new jakarta.enterprise.util.TypeLiteral<CompletionStage<Integer>>() {}).withThreadOffload(offload);
        if (useRetry) b = b.withRetry().maxRetries(3).delay(1, ChronoUnit.MILLIS).done();
        if (useTimeout) b = b.withTimeout().duration(6, ChronoUnit.MILLIS).done();
        var g = b.withBulkhead().limit(4).queueSize(4).done().build();
        AtomicInteger ok = new AtomicInteger(), timeouts = new AtomicInteger(), rejected = new AtomicInteger(), stuck = new AtomicInteger(), other = new AtomicInteger(), cancelled = new AtomicInteger();
        LongAdder execs = new LongAdder();
        run(threads, per, () -> {
            try {
                CompletableFuture<Integer> cf = g.get(() -> {
                    execs.increment();
                    int r = running.incrementAndGet(); max.accumulateAndGet(r, Math::max);
                    CompletableFuture<Integer> f = new CompletableFuture<>();
                    long d = ThreadLocalRandom.current().nextLong(0, 9_000_000);
                    sched.schedule(() -> { running.decrementAndGet(); f.complete(1); }, d, TimeUnit.NANOSECONDS);
                    return f;
                }).toCompletableFuture();
                if (cancel && ThreadLocalRandom.current().nextInt(5) == 0) { cf.cancel(true); cancelled.incrementAndGet(); return; }
                cf.get(20, TimeUnit.SECONDS);
                ok.incrementAndGet();
            } catch (ExecutionException e) {
                Throwable c = e.getCause();
                if (c instanceof org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException) timeouts.incrementAndGet();
                else if (c instanceof BulkheadException) rejected.incrementAndGet();
                else { other.incrementAndGet(); System.out.println("other: " + c); }
            } catch (java.util.concurrent.TimeoutException e) { stuck.incrementAndGet();
            } catch (CancellationException e) { cancelled.incrementAndGet();
            } catch (BulkheadException e) { rejected.incrementAndGet();
            } catch (Exception e) { other.incrementAndGet(); System.out.println("other: " + e); }
        });
        Thread.sleep(500);
        int post = postCheck(g, sched);
        int post2 = 0; Thread.sleep(3000); post2 = postCheck(g, sched);
        sched.shutdownNow();
        return "asyncStack offload=" + offload + " cancel=" + cancel + " retry=" + useRetry + " timeout=" + useTimeout + " ok=" + ok + " timeouts=" + timeouts + " rejected=" + rejected + " cancelled=" + cancelled + " stuck=" + stuck + " other=" + other
                + " actionExecutions=" + execs + " postQuiesceRejected=" + post + "/8 after3sMore=" + post2 + "/8"
                + ((stuck.get() > 0 || other.get() > 0 || post > 0 || post2 > 0) ? "  VIOLATION" : "");
    }

    static int postCheck(TypedGuard<CompletionStage<Integer>> g, ScheduledExecutorService sched) throws Exception {
        int post = 0;
        List<CompletableFuture<Integer>> fs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            try { fs.add(g.get(() -> { CompletableFuture<Integer> f = new CompletableFuture<>(); sched.schedule(() -> f.complete(1), 2, TimeUnit.MILLISECONDS); return f; }).toCompletableFuture()); }
            catch (BulkheadException e) { post++; }
        }
        for (var f : fs) { try { f.get(10, TimeUnit.SECONDS); } catch (ExecutionException e) { if (e.getCause() instanceof BulkheadException) post++; else if (e.getCause() instanceof org.eclipse.microprofile.faulttolerance.exceptions.TimeoutException) {} else post += 100; } catch (java.util.concurrent.TimeoutException e) { post += 1000; } }
        return post;
    }

    /** The last state an onStateChange observer was told about must equal the breaker's real state once it is quiet. */
    public static String cbObserverStale(int episodes, int threads, long delayMs, boolean viaMaintenance) throws Exception {
        int stale = 0; Map<String, Integer> kinds = new TreeMap<>();
        for (int e = 0; e < episodes; e++) {
            String name = "cb" + e + "-" + delayMs;
            AtomicReference<CircuitBreakerState> last = new AtomicReference<>(CircuitBreakerState.CLOSED);
            var b = Guard.create().withCircuitBreaker().name(name).requestVolumeThreshold(2).failureRatio(1.0).delay(delayMs, ChronoUnit.MILLIS).successThreshold(1);
            if (!viaMaintenance) b = b.onStateChange(last::set);
            Guard g = b.done().build();
            CircuitBreakerMaintenance m = CircuitBreakerMaintenance.get();
            if (viaMaintenance) m.onStateChange(name, last::set);
            long end = System.nanoTime() + 40_000_000L;
            AtomicBoolean fail = new AtomicBoolean(true);
            run(threads, 1, () -> {
                while (System.nanoTime() < end) {
                    try { g.call(() -> { if (fail.get()) throw new IllegalStateException(); return 1; }, Integer.class); } catch (IllegalStateException | CircuitBreakerOpenException x) { }
                    catch (Exception x) { throw new RuntimeException(x); }
                }
            });
            Thread.sleep(60);
            CircuitBreakerState real = m.currentState(name);
            if (real != last.get()) { stale++; kinds.merge("real=" + real + " observed=" + last.get(), 1, Integer::sum); }
        }
        return "cbObserverStale viaMaintenance=" + viaMaintenance + " delay=" + delayMs + "ms episodes=" + episodes + " threads=" + threads + " staleObserver=" + stale + " " + kinds + (stale > 0 ? "  VIOLATION" : "");
    }

    /** Half-open must admit at most successThreshold probes per episode, however many threads arrive together. */
    public static String cbProbeBound(int episodes, int threads, int success, boolean failingProbes) throws Exception {
        int worst = 0, over = 0, notReopened = 0, notClosed = 0;
        for (int e = 0; e < episodes; e++) {
            AtomicInteger execs = new AtomicInteger(); AtomicBoolean fail = new AtomicBoolean(true);
            AtomicReference<CircuitBreakerState> st = new AtomicReference<>(CircuitBreakerState.CLOSED);
            Guard g = Guard.create().withCircuitBreaker().requestVolumeThreshold(2).failureRatio(1.0).delay(40, ChronoUnit.MILLIS).successThreshold(success)
                    .onStateChange(st::set).done().build();
            for (int i = 0; i < 2; i++) { try { g.call(() -> { throw new IllegalStateException(); }, Integer.class); } catch (IllegalStateException x) { } }
            if (st.get() != CircuitBreakerState.OPEN) throw new IllegalStateException("not open");
            Thread.sleep(80); // delay elapsed, nobody called
            fail.set(failingProbes);
            run(threads, 1, () -> {
                try { g.call(() -> { execs.incrementAndGet(); sleepQuiet(20); if (fail.get()) throw new IllegalStateException(); return 1; }, Integer.class); }
                catch (CircuitBreakerOpenException | IllegalStateException x) { }
            });
            worst = Math.max(worst, execs.get());
            if (execs.get() > success) over++;
            Thread.sleep(100);
            if (failingProbes && st.get() == CircuitBreakerState.CLOSED) notReopened++;
            if (!failingProbes) { try { g.call(() -> 1, Integer.class); } catch (Exception x) { } if (st.get() != CircuitBreakerState.CLOSED) notClosed++; }
        }
        return "cbProbeBound episodes=" + episodes + " threads=" + threads + " successThreshold=" + success + " failingProbes=" + failingProbes
                + " maxExecutionsInEpisode=" + worst + " episodesOverThreshold=" + over + " notReopened=" + notReopened + " notClosed=" + notClosed
                + ((over > 0 || notReopened > 0 || notClosed > 0) ? "  VIOLATION" : "");
    }

    /** Circuit breaker liveness and probe bound under concurrent load with a flipping backend. */
    public static String circuitBreaker(int threads, long runMs, int success) throws Exception {
        AtomicBoolean failing = new AtomicBoolean(true);
        AtomicInteger states = new AtomicInteger();
        AtomicInteger running = new AtomicInteger(), maxHalfOpen = new AtomicInteger();
        AtomicReference<CircuitBreakerState> st = new AtomicReference<>(CircuitBreakerState.CLOSED);
        AtomicInteger halfOpenExecs = new AtomicInteger(), maxExecsInHalfOpenEpisode = new AtomicInteger();
        Guard g = Guard.create().withCircuitBreaker().requestVolumeThreshold(4).failureRatio(0.5).delay(30, ChronoUnit.MILLIS).successThreshold(success)
                .onStateChange(s -> { st.set(s); states.incrementAndGet(); if (s == CircuitBreakerState.HALF_OPEN) halfOpenExecs.set(0); }).done().build();
        LongAdder prevented = new LongAdder(), okc = new LongAdder(), failc = new LongAdder();
        long end = System.nanoTime() + runMs * 1_000_000L;
        Thread flipper = new Thread(() -> { while (System.nanoTime() < end) { sleepQuiet(100); failing.set(!failing.get()); } });
        flipper.start();
        run(threads, 1, () -> {
            while (System.nanoTime() < end) {
                try {
                    g.call(() -> {
                        if (st.get() == CircuitBreakerState.HALF_OPEN) maxExecsInHalfOpenEpisode.accumulateAndGet(halfOpenExecs.incrementAndGet(), Math::max);
                        if (failing.get()) throw new IllegalStateException("down");
                        return 1; }, Integer.class);
                    okc.increment();
                } catch (CircuitBreakerOpenException e) { prevented.increment(); }
                catch (IllegalStateException e) { failc.increment(); }
                catch (Exception e) { throw new RuntimeException(e); }
                sleepQuiet(1);
            }
        });
        flipper.join();
        // liveness: backend is healthy now (force it) and breaker must close within a bounded time
        failing.set(false);
        long deadline = System.nanoTime() + 3_000_000_000L; boolean closed = false;
        while (System.nanoTime() < deadline) {
            try { g.call(() -> 1, Integer.class); } catch (Exception e) { }
            if (st.get() == CircuitBreakerState.CLOSED) { closed = true; break; }
            sleepQuiet(10);
        }
        return "circuitBreaker threads=" + threads + " success=" + success + " ok=" + okc + " failed=" + failc + " prevented=" + prevented + " transitions=" + states
                + " maxExecutionsPerHalfOpenEpisodeObserved=" + maxExecsInHalfOpenEpisode + " closedAfterRecovery=" + closed + ((!closed) ? "  VIOLATION" : "");
    }

    static void run(int threads, int per, ThrowingRunnable r) throws Exception {
        ExecutorService ex = Executors.newFixedThreadPool(threads);
        CyclicBarrier bar = new CyclicBarrier(threads);
        List<Future<?>> fs = new ArrayList<>();
        for (int t = 0; t < threads; t++) fs.add(ex.submit(() -> { bar.await(); for (int i = 0; i < per; i++) r.run(); return null; }));
        for (var f : fs) f.get(120, TimeUnit.SECONDS);
        ex.shutdownNow();
    }

    interface ThrowingRunnable { void run() throws Exception; }

    public static void main(String[] a) throws Exception {
        String which = a.length > 0 ? a[0] : "all";
        int th = Integer.getInteger("threads", 16);
        java.util.function.Consumer<String> p = System.out::println;
        try {
            if (which.equals("all") || which.equals("bulkhead")) {
                p.accept(bulkheadSync(th, 5000, 4));
                p.accept(bulkheadAsync(th, 300, 4, 8, false, false));
                p.accept(bulkheadAsync(th, 300, 4, 8, true, false));
                p.accept(bulkheadAsync(th, 300, 4, 8, false, true));
                p.accept(bulkheadAsync(th, 300, 4, 8, true, true));
            }
            if (which.equals("all") || which.equals("timeout")) {
                p.accept(timeoutRace(8, 400, 20, false));
                p.accept(timeoutSpinRace(8, 400, 10, 0, -200, 400));
                p.accept(timeoutSpinRace(8, 400, 10, 2, -200, 400));
            }
            if (which.equals("spin")) {
                p.accept(timeoutSpinRace(th, Integer.getInteger("per", 1000), Long.getLong("to", 10), Integer.getInteger("retries", 2), Long.getLong("jl", -200), Long.getLong("jh", 400)));
            }
            if (which.equals("stale")) {
                for (long d : new long[] { Long.getLong("d", 0) }) for (boolean vm : new boolean[] { Boolean.getBoolean("vm") }) p.accept(cbObserverStale(Integer.getInteger("eps", 200), 8, d, vm));
            }
            if (which.equals("asynctt")) {
                for (int i = 0; i < Integer.getInteger("reps", 3); i++) p.accept(asyncStack(th, Integer.getInteger("per", 300), Boolean.parseBoolean(System.getProperty("offload", "true")), false, true, true));
            }
            if (which.equals("asyncv")) {
                for (boolean r : new boolean[] { false, true }) for (boolean t : new boolean[] { false, true }) p.accept(asyncStack(th, Integer.getInteger("per", 100), true, false, r, t));
            }
            if (which.equals("async")) {
                p.accept(asyncStack(th, 300, true, false));
                p.accept(asyncStack(th, 300, true, true));
                p.accept(asyncStack(th, 300, false, false));
            }
            if (which.equals("all") || which.equals("rate")) {
                for (RateLimitType t : RateLimitType.values()) p.accept(rateLimit(t, th, 50, 200, 2000, 0));
                p.accept(rateLimitSpacingConsumes());
                p.accept(rateLimitSpacingStarves(RateLimitType.FIXED));
                p.accept(rateLimitSpacingStarves(RateLimitType.ROLLING));
                p.accept(rateLimitSpacingStarves(RateLimitType.SMOOTH));
            }
            if (which.equals("all") || which.equals("cb")) {
                p.accept(cbProbeBound(150, 16, 2, true));
                p.accept(cbProbeBound(150, 16, 1, true));
                p.accept(cbProbeBound(150, 16, 3, false));
                p.accept(cbProbeBound(150, 16, 1, false));
                p.accept(circuitBreaker(8, 3000, 2));
                p.accept(circuitBreaker(8, 3000, 1));
            }
        } finally {
            io.smallrye.faulttolerance.standalone.StandaloneFaultTolerance.shutdown();
            System.exit(0);
        }
    }
}
