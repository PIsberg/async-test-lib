package com.example;

import io.micronaut.context.ApplicationContext;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

/** Plain-thread scenarios, no async-test-lib involvement. */
class PlainTest {
    interface Task { void run(int i) throws Exception; }
    static void par(int threads, int per, Task t) throws Exception {
        var pool = Executors.newFixedThreadPool(threads); var bar = new CyclicBarrier(threads); var fs = new ArrayList<Future<?>>();
        for (int w = 0; w < threads; w++) { int ww = w; fs.add(pool.submit(() -> { bar.await(); for (int i = 0; i < per; i++) t.run(ww * per + i); return null; })); }
        for (var f : fs) f.get(); pool.shutdown();
    }

    @Test void singletonOnce() throws Exception {
        int bad = 0;
        for (int r = 0; r < 200; r++) {
            Beans.LAZY.set(0);
            try (var ctx = ApplicationContext.run()) {
                var seen = ConcurrentHashMap.<Integer>newKeySet();
                par(16, 1, i -> seen.add(ctx.getBean(Beans.Lazy.class).n));
                if (Beans.LAZY.get() != 1 || seen.size() != 1) bad++;
            }
        }
        System.out.println("RESULT singletonOnce bad rounds=" + bad + "/200");
    }

    @Test void cacheable() throws Exception {
        for (String m : new String[]{"compute", "computeAtomic"}) {
            int extra = 0, wrong = 0;
            for (int r = 0; r < 50; r++) {
                Beans.CACHED.set(0);
                try (var ctx = ApplicationContext.run(Map.of("micronaut.caches.c.maximum-size", 100, "micronaut.caches.c2.maximum-size", 100))) {
                    var svc = ctx.getBean(Beans.Svc.class);
                    par(16, 20, i -> { var v = m.equals("compute") ? svc.compute(i % 20) : svc.computeAtomic(i % 20); if (!v.equals("v" + (i % 20))) throw new IllegalStateException(v); });
                    extra += Beans.CACHED.get() - 20;
                }
            }
            System.out.println("RESULT cacheable " + m + " extra invocations over 20 keys x 50 rounds=" + extra);
        }
    }

    @Test void refreshableDuplicates() throws Exception {
        int rounds = 100, dupRounds = 0; long extraNew = 0, leftLive = 0, maxLive = 0;
        for (int r = 0; r < rounds; r++) {
            Beans.DUP_NEW.set(0); Beans.DUP_POST.set(0); Beans.DUP_PRE.set(0); Beans.DUP_LIVE.set(0); Beans.DUP_MAXLIVE.set(0);
            try (var ctx = ApplicationContext.run()) {
                var pool = ctx.getBean(Beans.Pool.class);
                par(16, 1, i -> pool.ping());
                int n = Beans.DUP_NEW.get(); if (n > 2) { dupRounds++; extraNew += n - 2; } // n counts the proxy instance and the targets
                maxLive = Math.max(maxLive, Beans.DUP_MAXLIVE.get());
                if (Beans.DUP_LIVE.get() != 2) leftLive++; // proxy instance + the one target
            }
        }
        System.out.println("RESULT refreshableDuplicates rounds with more than one target constructed=" + dupRounds + "/" + rounds + " duplicate targets=" + extraNew + " rounds ending with live!=2 (proxy + target)=" + leftLive + " max live at once=" + maxLive);
    }

    @Test void envPropertySources() throws Exception {
        int lost = 0, errs = 0;
        for (int r = 0; r < 100; r++) {
            try (var ctx = ApplicationContext.run()) {
                var env = ctx.getEnvironment();
                var stop = new AtomicBoolean();
                var t = new Thread(() -> { while (!stop.get()) { try { env.refresh(); } catch (Throwable e) { } } });
                t.start();
                try { par(16, 5, i -> env.addPropertySource("ps" + i, Map.of("k" + i, i))); } catch (Throwable e) { errs++; System.out.println("ERR " + e); }
                stop.set(true); t.join();
                env.refresh();
                for (int i = 0; i < 80; i++) if (env.getProperty("k" + i, Integer.class).orElse(-1) != i) { lost++; break; }
            }
        }
        System.out.println("RESULT envPropertySources rounds losing a property source=" + lost + "/100 errors=" + errs);
    }

    @Test void registerSingleton() throws Exception {
        for (boolean inject : new boolean[]{true, false}) {
            int cme = 0, otherErr = 0, lostRounds = 0, lost = 0; var kinds = new ConcurrentHashMap<String, Integer>();
            for (int r = 0; r < 100; r++) {
                try (var ctx = ApplicationContext.run()) {
                    var errs = new AtomicInteger();
                    par(16, 20, i -> { try { ctx.registerSingleton(String.class, "s" + i, io.micronaut.inject.qualifiers.Qualifiers.byName("n" + i), inject); } catch (RuntimeException e) { errs.incrementAndGet(); kinds.merge(e.getClass().getName(), 1, Integer::sum); } });
                    int found = 0; boolean corrupt = false;
                    try { for (int i = 0; i < 320; i++) if (ctx.findBean(String.class, io.micronaut.inject.qualifiers.Qualifiers.byName("n" + i)).isPresent()) found++; } catch (RuntimeException e) { corrupt = true; kinds.merge("afterwards:" + e.getClass().getName(), 1, Integer::sum); }
                    if (errs.get() > 0 || corrupt) otherErr++;
                    if (!corrupt && found + errs.get() < 320) { lostRounds++; lost += 320 - found - errs.get(); }
                }
            }
            System.out.println("RESULT registerSingleton inject=" + inject + " rounds with an exception=" + otherErr + "/100 " + kinds + " rounds with a registration that returned normally but is missing=" + lostRounds + " (" + lost + " registrations)");
        }
    }

    @Test void registerWhileLookup() throws Exception {
        int rounds = 100, bad = 0; var kinds = new ConcurrentHashMap<String, Integer>();
        for (int r = 0; r < rounds; r++) {
            try (var ctx = ApplicationContext.run()) {
                var stop = new AtomicBoolean(); var readers = new ArrayList<Thread>(); var errs = new AtomicInteger();
                for (int k = 0; k < 4; k++) { var t = new Thread(() -> { while (!stop.get()) { try { ctx.getBeansOfType(String.class); ctx.findBean(String.class, io.micronaut.inject.qualifiers.Qualifiers.byName("x")); } catch (RuntimeException e) { errs.incrementAndGet(); kinds.merge(e.getClass().getName(), 1, Integer::sum); } } }); t.start(); readers.add(t); }
                for (int i = 0; i < 100; i++) ctx.registerSingleton(String.class, "s" + i, io.micronaut.inject.qualifiers.Qualifiers.byName("n" + i), false);
                stop.set(true); for (var t : readers) t.join();
                if (errs.get() > 0) bad++;
            }
        }
        System.out.println("RESULT registerWhileLookup rounds where a reader threw=" + bad + "/" + rounds + " " + kinds);
    }

    @Test void stopWhileGetBean() throws Exception {
        int hang = 0, odd = 0;
        for (int r = 0; r < 100; r++) {
            var ctx = ApplicationContext.run();
            var pool = Executors.newFixedThreadPool(8); var fs = new ArrayList<Future<?>>();
            var go = new CountDownLatch(1);
            for (int w = 0; w < 8; w++) fs.add(pool.submit(() -> { go.await(); for (int i = 0; i < 300; i++) { try { ctx.getBean(Beans.Proto.class); ctx.getBean(Beans.Lazy.class); } catch (io.micronaut.context.exceptions.BeanContextException | IllegalStateException e) { } } return null; }));
            go.countDown(); Thread.sleep(2); ctx.close();
            for (var f : fs) { try { f.get(20, TimeUnit.SECONDS); } catch (TimeoutException e) { hang++; } catch (ExecutionException e) { odd++; if (odd < 4) System.out.println("ODD " + e.getCause()); } }
            pool.shutdownNow();
        }
        System.out.println("RESULT stopWhileGetBean hangs=" + hang + " unexpected exceptions=" + odd);
    }

    @Test void refreshableSequential() throws Exception {
        Beans.DUP_NEW.set(0); Beans.DUP_POST.set(0); Beans.DUP_PRE.set(0); Beans.DUP_LIVE.set(0);
        try (var ctx = ApplicationContext.run()) {
            var pool = ctx.getBean(Beans.Pool.class);
            for (int i = 0; i < 20; i++) pool.ping();
            System.out.println("RESULT sequential new=" + Beans.DUP_NEW + " post=" + Beans.DUP_POST + " pre=" + Beans.DUP_PRE + " live=" + Beans.DUP_LIVE);
        }
        System.out.println("RESULT sequential after close new=" + Beans.DUP_NEW + " post=" + Beans.DUP_POST + " pre=" + Beans.DUP_PRE + " live=" + Beans.DUP_LIVE);
    }

    @Test void refreshable() throws Exception {
        int bad = 0;
        for (int r = 0; r < 100; r++) {
            Beans.REF.set(0);
            try (var ctx = ApplicationContext.run()) {
                var ref = ctx.getBean(Beans.Ref.class);
                var stop = new AtomicBoolean(); var refs = new AtomicInteger();
                var t = new Thread(() -> { while (!stop.get()) { ctx.publishEvent(new io.micronaut.runtime.context.scope.refresh.RefreshEvent()); refs.incrementAndGet(); } });
                t.start();
                var mono = new AtomicBoolean(false); var last = new ConcurrentHashMap<Long,Integer>();
                try { par(8, 500, i -> { int id = ref.id(); last.merge(Thread.currentThread().threadId(), id, Math::max); }); } catch (Throwable e) { bad++; System.out.println("ERR " + e); }
                stop.set(true); t.join();
                if (Beans.REF.get() > refs.get() + 1) { bad++; System.out.println("instances " + Beans.REF.get() + " refreshes " + refs); }
            }
        }
        System.out.println("RESULT refreshable bad rounds=" + bad);
    }
}
