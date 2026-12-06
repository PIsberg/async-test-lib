package com.example;

import io.quarkus.arc.Arc;
import io.quarkus.arc.ArcContainer;
import io.quarkus.arc.ManagedContext;
import io.quarkus.arc.InjectableContext;
import jakarta.enterprise.event.Event;
import jakarta.enterprise.inject.Instance;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;

/** Agent-free races against a freshly initialised container per round. */
class PlainTest {
    static final int THREADS = Integer.getInteger("threads", 16), ROUNDS = Integer.getInteger("rounds", 300);

    interface Body { void run(int idx) throws Throwable; }

    static List<Throwable> race(int n, Body b) throws Exception {
        var go = new CyclicBarrier(n); var errs = Collections.synchronizedList(new ArrayList<Throwable>());
        var ts = new ArrayList<Thread>();
        for (int i = 0; i < n; i++) { int idx = i; var t = new Thread(() -> { try { go.await(); b.run(idx); } catch (Throwable e) { errs.add(e); } }); ts.add(t); t.start(); }
        for (var t : ts) t.join(20000);
        return errs;
    }

    @Test void lazyInit() throws Exception {
        int dupApp = 0, dupSing = 0, stale = 0, errors = 0;
        for (int r = 0; r < ROUNDS; r++) {
            Arc.shutdown(); Boot.start0(); Beans.reset();
            var stales = new AtomicInteger();
            var errs = race(THREADS, i -> {
                var c = Arc.container();
                if (c.instance(Beans.App.class).get().hello() != 1) stales.incrementAndGet();
                if (c.instance(Beans.Sing.class).get().hello() != 1) stales.incrementAndGet();
            });
            errors += errs.size(); stale += stales.get();
            if (Beans.appCreated.get() != 1) dupApp++;
            if (Beans.singCreated.get() != 1) dupSing++;
        }
        System.out.println("RESULT lazyInit rounds=" + ROUNDS + " dupApp=" + dupApp + " dupSing=" + dupSing + " stale=" + stale + " errors=" + errors);
    }

    @Test void dependentDestroy() throws Exception {
        int leaks = 0, doubleDestroy = 0, errors = 0;
        for (int r = 0; r < ROUNDS; r++) {
            Arc.shutdown(); Boot.start0(); Beans.reset();
            var handle = Arc.container().instance(Beans.Dep.class);
            handle.get();
            // many threads destroy the same handle
            var errs = race(THREADS, i -> handle.destroy());
            errors += errs.size();
            if (Beans.depDestroyed.get() > 1) doubleDestroy++;
            // Instance<T> create / destroy from many threads
            Instance<Beans.Dep> inst = Arc.container().select(Beans.Dep.class);
            errs = race(THREADS, i -> { var d = inst.get(); inst.destroy(d); });
            errors += errs.size();
            if (Beans.depCreated.get() != Beans.depDestroyed.get() + (Beans.depDestroyed.get() > 0 && false ? 0 : 0) + 0 && Beans.depCreated.get() - 1 != Beans.depDestroyed.get() - 0 && Beans.depCreated.get() != Beans.depDestroyed.get()) leaks++;
        }
        System.out.println("RESULT dependentDestroy rounds=" + ROUNDS + " doubleDestroy=" + doubleDestroy + " leaks=" + leaks + " errors=" + errors);
    }

    @Test void shutdownDestroysOnce() throws Exception {
        int bad = 0, errors = 0; var kinds = new TreeMap<String, Integer>();
        for (int r = 0; r < ROUNDS; r++) {
            Arc.shutdown(); Boot.start0(); Beans.reset();
            var started = new CountDownLatch(1);
            var errs = race(THREADS, i -> {
                if (i == 0) { started.await(); Arc.shutdown(); return; }
                started.countDown();
                for (int k = 0; k < 50; k++) { var c = Arc.container(); if (c == null) break; c.instance(Beans.App.class).get().hello(); c.instance(Beans.Sing.class).get().hello(); }
            });
            errors += errs.size();
            for (var e : errs) kinds.merge(e.getClass().getSimpleName() + ": " + e.getMessage(), 1, Integer::sum);
            if (Beans.appCreated.get() != Beans.appDestroyed.get() || Beans.singCreated.get() != Beans.singDestroyed.get()) { bad++; if (bad <= 5) System.out.println("  app " + Beans.appCreated + "/" + Beans.appDestroyed + " sing " + Beans.singCreated + "/" + Beans.singDestroyed); }
        }
        System.out.println("RESULT shutdown rounds=" + ROUNDS + " createdNotDestroyed=" + bad + " errors=" + errors + " " + kinds);
    }

    /** A bean first used from another bean's @PreDestroy while the application context is being destroyed. */
    @Test void firstUseDuringShutdown() throws Exception {
        int leaked = 0;
        for (int r = 0; r < 20; r++) {
            Arc.shutdown(); Boot.start0(); Beans.reset();
            Arc.container().instance(Beans.Closer.class).get().ping();
            Arc.shutdown();
            if (Beans.lateCreated.get() != Beans.lateDestroyed.get()) leaked++;
        }
        System.out.println("RESULT firstUseDuringShutdown rounds=20 createdNotDestroyed=" + leaked);
    }

    /** A bean still inside its @PostConstruct when the container shuts down. */
    @Test void shutdownDuringCreation() throws Exception {
        int leakedApp = 0, leakedSing = 0, leakedReq = 0, threadErrors = 0;
        Beans.initNanos = 5_000_000L;
        try {
            for (int r = 0; r < 40; r++) {
                Arc.shutdown(); Boot.start0(); Beans.reset();
                var c = Arc.container();
                var errs = race(3, i -> {
                    if (i == 0) c.instance(Beans.App.class).get().hello();
                    else if (i == 1) c.instance(Beans.Sing.class).get().hello();
                    else { Thread.sleep(1); Arc.shutdown(); }
                });
                threadErrors += errs.size();
                if (Beans.appCreated.get() != Beans.appDestroyed.get()) leakedApp++;
                if (Beans.singCreated.get() != Beans.singDestroyed.get()) leakedSing++;
            }
            for (int r = 0; r < 40; r++) {
                Arc.shutdown(); Boot.start0(); Beans.reset();
                var rc = Arc.container().requestContext(); rc.activate(); var st = rc.getState();
                var errs = race(2, i -> {
                    if (i == 0) { rc.activate(st); try { Arc.container().instance(Beans.Req.class).get().set("x"); } finally { rc.deactivate(); } }
                    else { Thread.sleep(1); rc.destroy(st); }
                });
                threadErrors += errs.size();
                if (Beans.reqCreated.get() != Beans.reqDestroyed.get()) leakedReq++;
            }
        } finally { Beans.initNanos = 0; }
        System.out.println("RESULT shutdownDuringCreation rounds=40 leakedApp=" + leakedApp + " leakedSing=" + leakedSing + " leakedReq=" + leakedReq + " threadErrors=" + threadErrors);
    }

    @Test void requestContext() throws Exception {
        int dup = 0, leak = 0, errors = 0, cross = 0;
        for (int r = 0; r < ROUNDS; r++) {
            Arc.shutdown(); Boot.start0(); Beans.reset();
            ArcContainer c = Arc.container(); ManagedContext rc = c.requestContext();
            rc.activate();
            var state = rc.getState();
            var errs = race(THREADS, i -> {
                rc.activate(state);
                try { c.instance(Beans.Req.class).get().set("x"); } finally { rc.deactivate(); }
            });
            errors += errs.size();
            if (Beans.reqCreated.get() != 1) dup++;
            rc.terminate();
            if (Beans.reqDestroyed.get() != Beans.reqCreated.get()) leak++;
            // request context isolation: each thread own context
            var errs2 = race(THREADS, i -> {
                rc.activate();
                try { var q = c.instance(Beans.Req.class).get(); q.set("t" + i); Thread.yield(); if (!("t" + i).equals(q.value())) throw new IllegalStateException("cross " + q.value()); } finally { rc.terminate(); }
            });
            for (var e : errs2) if (e instanceof IllegalStateException) cross++; else errors++;
        }
        System.out.println("RESULT requestContext rounds=" + ROUNDS + " dupReq=" + dup + " leaked=" + leak + " cross=" + cross + " errors=" + errors);
    }

    @Test void events() throws Exception {
        int lost = 0, lostAsync = 0, errors = 0;
        for (int r = 0; r < ROUNDS; r++) {
            Arc.shutdown(); Boot.start0(); Beans.reset();
            Event<String> ev = Arc.container().beanManager().getEvent().select(String.class);
            Event<Integer> evi = Arc.container().beanManager().getEvent().select(Integer.class);
            var futs = Collections.synchronizedList(new ArrayList<CompletionStage<Integer>>());
            var errs = race(THREADS, i -> { ev.fire("a"); futs.add(evi.fireAsync(1)); });
            errors += errs.size();
            for (var f : futs) f.toCompletableFuture().get(10, TimeUnit.SECONDS);
            if (Beans.observed.get() != THREADS) lost++;
            if (Beans.observedAsync.get() != THREADS) lostAsync++;
        }
        System.out.println("RESULT events rounds=" + ROUNDS + " lostSync=" + lost + " lostAsync=" + lostAsync + " errors=" + errors);
    }
}
