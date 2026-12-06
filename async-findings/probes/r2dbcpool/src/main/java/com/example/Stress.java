package com.example;

import io.r2dbc.pool.ConnectionPool;
import io.r2dbc.pool.ConnectionPoolConfiguration;
import io.r2dbc.spi.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import org.reactivestreams.Publisher;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;

/** Agent-free scenarios against r2dbc-pool 1.0.2 over r2dbc-h2. Run: java -cp ... com.example.Stress A|B|C|D|E|F [threads] [per]. */
public final class Stress {
    static final AtomicInteger DB = new AtomicInteger();

    static ConnectionFactory h2() {
        return ConnectionFactories.get("r2dbc:h2:mem:///db" + DB.incrementAndGet() + "?options=DB_CLOSE_DELAY=-1");
    }

    static Object under(Connection c) { return c instanceof Wrapped<?> w ? w.unwrap() : c; }

    static String metrics(ConnectionPool p) {
        var m = p.getMetrics().get();
        return "acquired=" + m.acquiredSize() + " allocated=" + m.allocatedSize() + " idle=" + m.idleSize() + " pending=" + m.pendingAcquireSize();
    }

    public static void main(String[] a) throws Exception {
        String s = a.length > 0 ? a[0] : "A";
        int threads = a.length > 1 ? Integer.parseInt(a[1]) : 16, per = a.length > 2 ? Integer.parseInt(a[2]) : 500;
        switch (s) {
            case "A" -> exclusive(threads, per);
            case "B" -> cancelStorm(threads, per, Duration.ofSeconds(30));
            case "B2" -> cancelStorm(threads, per, Duration.ofMillis(3));
            case "C" -> disposeDuringUse(threads);
            case "D" -> eviction(threads, per);
            case "E" -> transactions(threads, per);
            case "F" -> doubleClose();
            case "H" -> cancelledCloseH2(threads, per);
            case "I" -> brokenIdle(threads == 1);
            case "J" -> syncThrow();
            case "K" -> disposeThenRelease();
            case "L" -> warmupRace(threads, per);
            case "G" -> cancelledClose(threads, false);
            default -> throw new IllegalArgumentException(s);
        }
        System.exit(0);
    }

    static void run(int threads, Runnable body) throws Exception {
        var ex = Executors.newFixedThreadPool(threads);
        var go = new CountDownLatch(1);
        var fs = new ArrayList<Future<?>>();
        for (int i = 0; i < threads; i++) fs.add(ex.submit(() -> { go.await(); body.run(); return null; }));
        go.countDown();
        for (var f : fs) f.get(120, TimeUnit.SECONDS);
        ex.shutdown();
    }

    /** A: maxSize 4, N threads acquire, mark the underlying connection owned, query, release. Two owners of one connection = defect. */
    static void exclusive(int threads, int per) throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(4).maxAcquireTime(Duration.ofSeconds(30)).build());
        var owned = ConcurrentHashMap.<Object>newKeySet();
        var dup = new AtomicInteger(); var errs = new AtomicInteger(); var ok = new AtomicInteger();
        run(threads, () -> {
            for (int i = 0; i < per; i++) {
                try {
                    var c = Mono.from(pool.create()).block();
                    var u = under(c);
                    if (!owned.add(u)) dup.incrementAndGet();
                    Mono.from(c.createStatement("select 1").execute()).flatMap(r -> Mono.from(r.map((row, m) -> 1))).block();
                    owned.remove(u);
                    Mono.from(c.close()).block(); ok.incrementAndGet();
                } catch (Throwable t) { errs.incrementAndGet(); if (errs.get() < 4) t.printStackTrace(); }
            }
        });
        System.out.println("A ok=" + ok + " dup=" + dup + " errs=" + errs + " " + metrics(pool));
        pool.dispose();
    }

    /** B: acquires cancelled at random moments, with holders in between; afterwards every permit must be recoverable. */
    static void cancelStorm(int threads, int per, Duration maxAcquire) throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(3).maxAcquireTime(maxAcquire).validationQuery("select 1").build());
        var owned = ConcurrentHashMap.<Object>newKeySet();
        var dup = new AtomicInteger(); var got = new AtomicInteger(); var cancelled = new AtomicInteger(); var timeouts = new AtomicInteger();
        run(threads, () -> {
            var rnd = ThreadLocalRandom.current();
            for (int i = 0; i < per; i++) {
                var latch = new CountDownLatch(1);
                var holder = new AtomicReference<Connection>();
                Disposable d = pool.create().subscribe(c -> {
                    var u = under(c);
                    if (!owned.add(u)) dup.incrementAndGet();
                    holder.set(c); got.incrementAndGet();
                }, e -> { timeouts.incrementAndGet(); latch.countDown(); }, latch::countDown);
                LockSupport.parkNanos(rnd.nextInt(0, 400_000));
                if (holder.get() == null) { d.dispose(); cancelled.incrementAndGet(); }
                var c = holder.get();
                if (c != null) {
                    LockSupport.parkNanos(rnd.nextInt(0, 200_000));
                    owned.remove(under(c));
                    Mono.from(c.close()).block();
                }
            }
        });
        Thread.sleep(500);
        System.out.println("B got=" + got + " cancelled=" + cancelled + " timeouts=" + timeouts + " dup=" + dup + " " + metrics(pool));
        // recover: all three permits must be acquirable at once
        var held = new ArrayList<Connection>(); int fail = 0;
        for (int i = 0; i < 3; i++) {
            try { held.add(Mono.from(pool.create()).block(Duration.ofSeconds(3))); } catch (Throwable t) { fail++; }
        }
        System.out.println("B recover acquired=" + held.size() + " failed=" + fail + " " + metrics(pool));
        pool.dispose();
    }

    /** C: dispose the pool while holders and pending acquirers exist; nothing may hang. */
    static void disposeDuringUse(int rounds) throws Exception {
        int hangs = 0, leaked = 0, strange = 0;
        for (int r = 0; r < rounds; r++) {
            var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(2).maxAcquireTime(Duration.ofSeconds(5)).build());
            var held = new ArrayList<Connection>();
            held.add(Mono.from(pool.create()).block()); held.add(Mono.from(pool.create()).block());
            var results = new ConcurrentLinkedQueue<String>();
            var done = new CountDownLatch(6);
            for (int i = 0; i < 6; i++) pool.create().subscribe(c -> { results.add("conn"); done.countDown(); }, e -> { results.add(e.getClass().getSimpleName()); done.countDown(); });
            Thread.sleep(2);
            var t = new Thread(() -> { try { pool.dispose(); } catch (Throwable e) { results.add("disposeErr:" + e); } });
            t.start();
            for (var c : held) { try { Mono.from(c.close()).block(Duration.ofSeconds(5)); } catch (Throwable e) { results.add("closeErr:" + e.getClass().getSimpleName()); } }
            t.join(8000);
            boolean pendingDone = done.await(6, TimeUnit.SECONDS);
            if (t.isAlive()) hangs++;
            if (!pendingDone) leaked++;
            if (results.stream().anyMatch(x -> x.startsWith("conn") || x.contains("Err"))) { strange++; if (strange < 4) System.out.println("C round " + r + " " + results); }
        }
        System.out.println("C rounds=" + rounds + " disposeHangs=" + hangs + " pendingAcquiresNeverCompleted=" + leaked + " unusual=" + strange);
    }

    /** D: maxIdleTime eviction with background eviction while acquirers run; an acquired connection must be usable. */
    static void eviction(int threads, int per) throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(4).minIdle(2).maxIdleTime(Duration.ofMillis(15))
            .backgroundEvictionInterval(Duration.ofMillis(5)).maxAcquireTime(Duration.ofSeconds(10)).build());
        pool.warmup().block();
        var errs = new ConcurrentHashMap<String, AtomicInteger>(); var ok = new AtomicInteger();
        run(threads, () -> {
            for (int i = 0; i < per; i++) {
                try {
                    var c = Mono.from(pool.create()).block();
                    try {
                        LockSupport.parkNanos(ThreadLocalRandom.current().nextInt(0, 30_000_000));
                        Mono.from(c.createStatement("select 1").execute()).flatMap(r -> Mono.from(r.map((row, m) -> 1))).block();
                        ok.incrementAndGet();
                    } finally { Mono.from(c.close()).block(); }
                } catch (Throwable t) { errs.computeIfAbsent(t.getClass().getSimpleName() + ":" + t.getMessage(), k -> new AtomicInteger()).incrementAndGet(); }
            }
        });
        Thread.sleep(300);
        System.out.println("D ok=" + ok + " errs=" + errs + " " + metrics(pool));
        pool.dispose();
    }

    /** E: begin, insert, then commit or close without commit (rollback on release). Rows must equal commits. */
    static void transactions(int threads, int per) throws Exception {
        var cf = h2();
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(cf).maxSize(4).maxAcquireTime(Duration.ofSeconds(30)).build());
        var c0 = Mono.from(pool.create()).block();
        Mono.from(c0.createStatement("create table t(id int primary key)").execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).block();
        Mono.from(c0.close()).block();
        var seq = new AtomicInteger(); var commits = new AtomicInteger(); var errs = new AtomicInteger();
        run(threads, () -> {
            for (int i = 0; i < per; i++) {
                try {
                    var c = Mono.from(pool.create()).block();
                    Mono.from(c.beginTransaction()).block();
                    int id = seq.incrementAndGet();
                    Mono.from(c.createStatement("insert into t values (" + id + ")").execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).block();
                    if ((id & 1) == 0) { Mono.from(c.commitTransaction()).block(); commits.incrementAndGet(); }
                    Mono.from(c.close()).block();
                } catch (Throwable t) { errs.incrementAndGet(); if (errs.get() < 4) t.printStackTrace(); }
            }
        });
        var c = Mono.from(pool.create()).block();
        int rows = Mono.from(c.createStatement("select count(*) from t").execute()).flatMap(r -> Mono.from(r.map((row, m) -> row.get(0, Number.class).intValue()))).block();
        boolean ac = c.isAutoCommit();
        Mono.from(c.close()).block();
        System.out.println("E commits=" + commits + " rows=" + rows + " errs=" + errs + " autoCommitAfter=" + ac + " " + metrics(pool));
        pool.dispose();
    }


    /** Wraps a factory so that rollbackTransaction takes delayMs (a slow server), everything else untouched. */
    static ConnectionFactory slowRollback(ConnectionFactory f, long delayMs) {
        return new ConnectionFactory() {
            public Publisher<? extends Connection> create() {
                return Mono.from(f.create()).map(c -> (Connection) java.lang.reflect.Proxy.newProxyInstance(Stress.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, args) -> {
                    if (m.getName().equals("rollbackTransaction") && args == null) return Mono.from(c.rollbackTransaction()).delaySubscription(Duration.ofMillis(delayMs));
                    try { return m.invoke(c, args); } catch (java.lang.reflect.InvocationTargetException e) { System.err.println("PROXY " + m + " -> " + e.getCause()); throw e.getCause(); } catch (Throwable t) { System.err.println("PROXY2 " + m + " -> " + t); throw t; }
                }));
            }
            public ConnectionFactoryMetadata getMetadata() { return f.getMetadata(); }
        };
    }

    /** G: the caller cancels close() while the release is still rolling back. Is the permit ever returned? */
    static void cancelledClose(int rounds, boolean patched) throws Exception {
        int leaked = 0, stuckClose = 0;
        for (int r = 0; r < rounds; r++) {
            var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(slowRollback(h2(), 50)).maxSize(1).build());
            var c = Mono.from(pool.create()).block();
            Mono.from(c.beginTransaction()).block();
            Disposable d = Mono.from(c.close()).subscribe();   // release starts: validate, then the (slow) rollback
            Thread.sleep(10);
            d.dispose();                                       // e.g. a timeout or a cancelled request in the caller
            Thread.sleep(150);
            try { Mono.from(c.close()).block(Duration.ofSeconds(1)); } catch (IllegalStateException e) { stuckClose++; }
            try { Mono.from(pool.create()).block(Duration.ofSeconds(1)); } catch (Throwable t) { leaked++; }
            System.out.println("G round " + r + " " + metrics(pool));
            pool.dispose();
        }
        System.out.println("G rounds=" + rounds + " permitNeverReturned=" + leaked + " secondCloseThrows=" + stuckClose);
    }


    /** H: plain H2, no proxy: close() cancelled at random moments by many threads; afterwards no connection may stay acquired. */
    static void cancelledCloseH2(int threads, int per) throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(8).build());
        var c0 = Mono.from(pool.create()).block();
        Mono.from(c0.createStatement("create table t(id int primary key)").execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).block();
        Mono.from(c0.close()).block();
        var seq = new AtomicInteger(); var errs = new AtomicInteger(); var cancels = new AtomicInteger();
        run(threads, () -> {
            var rnd = ThreadLocalRandom.current();
            for (int i = 0; i < per; i++) {
                try {
                    var c = Mono.from(pool.create()).timeout(Duration.ofSeconds(2)).block();
                    Mono.from(c.beginTransaction()).block();
                    Mono.from(c.createStatement("insert into t values (" + seq.incrementAndGet() + ")").execute()).flatMap(r -> Mono.from(r.getRowsUpdated())).block();
                    Disposable d = Mono.from(c.close()).subscribe();
                    LockSupport.parkNanos(rnd.nextInt(0, 150_000));
                    d.dispose(); cancels.incrementAndGet();
                } catch (Throwable t) { errs.incrementAndGet(); if (errs.get() < 3) System.out.println("H err " + t); }
            }
        });
        Thread.sleep(1000);
        System.out.println("H cancelledCloses=" + cancels + " errs=" + errs + " " + metrics(pool) + "  (acquired must be 0)");
        System.exit(0);
    }


    /** I: an idle connection is closed behind the pool's back; the next acquire with a validation query must fail or recover, not hang or lose the slot. */
    static void brokenIdle(boolean query) throws Exception {
        var cfg = ConnectionPoolConfiguration.builder(h2()).maxSize(1).maxAcquireTime(Duration.ofSeconds(3));
        if (query) cfg.validationQuery("select 1");
        var pool = new ConnectionPool(cfg.build());
        var c = Mono.from(pool.create()).block();
        var raw = (Connection) under(c);
        Mono.from(c.close()).block();                       // idle in the pool
        Mono.from(raw.close()).block();                     // the server (or network) drops it
        for (int i = 1; i <= 3; i++) {
            String r;
            try { var c2 = Mono.from(pool.create()).block(Duration.ofSeconds(5)); r = "got " + (under(c2) == raw ? "the dead one" : "a new one"); Mono.from(c2.close()).block(Duration.ofSeconds(5)); }
            catch (Throwable t) { r = "failed " + t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()).split("\n")[0]; }
            System.out.println("I validationQuery=" + query + " attempt " + i + ": " + r + " | " + metrics(pool));
        }
        System.exit(0);
    }


    /** J: a driver whose createStatement throws synchronously on a dead connection (validationQuery set). */
    static void syncThrow() throws Exception {
        var inner = h2();
        var dead = new AtomicBoolean();
        ConnectionFactory f = new ConnectionFactory() {
            public Publisher<? extends Connection> create() {
                return Mono.from(inner.create()).map(c -> (Connection) java.lang.reflect.Proxy.newProxyInstance(Stress.class.getClassLoader(), new Class<?>[] {Connection.class}, (p, m, args) -> {
                    if (dead.get() && m.getName().equals("createStatement")) throw new IllegalStateException("connection is closed");
                    try { return m.invoke(c, args); } catch (java.lang.reflect.InvocationTargetException e) { throw e.getCause(); }
                }));
            }
            public ConnectionFactoryMetadata getMetadata() { return inner.getMetadata(); }
        };
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(f).maxSize(1).validationQuery("select 1").build());
        var c = Mono.from(pool.create()).block();
        Mono.from(c.close()).block();
        System.out.println("J before: " + metrics(pool));
        dead.set(true);
        try { Mono.from(pool.create()).block(Duration.ofSeconds(3)); System.out.println("J got a connection"); }
        catch (Throwable t) { System.out.println("J acquire: " + t.getClass().getSimpleName() + " " + String.valueOf(t.getMessage()).split("\n")[0]); }
        System.out.println("J after: " + metrics(pool));
        dead.set(false);
        try { var c3 = Mono.from(pool.create()).block(Duration.ofSeconds(3)); System.out.println("J later acquire works"); }
        catch (Throwable t) { System.out.println("J later acquire: " + t.getClass().getSimpleName() + " " + String.valueOf(t.getMessage()).split("\n")[0]); }
        System.out.println("J end: " + metrics(pool));
        System.exit(0);
    }


    /** K: pool disposed while two connections are out; closing them afterwards must close the physical connections. */
    static void disposeThenRelease() throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(2).build());
        var c1 = Mono.from(pool.create()).block(); var c2 = Mono.from(pool.create()).block();
        var raw1 = (Connection) under(c1); var raw2 = (Connection) under(c2);
        var pend = new ConcurrentLinkedQueue<String>();
        pool.create().subscribe(c -> pend.add("conn"), e -> pend.add(e.getClass().getSimpleName()));
        pool.dispose();
        Thread.sleep(50);
        System.out.println("K pending after dispose: " + pend + " disposed=" + pool.isDisposed() + " " + metrics(pool));
        Mono.from(c1.close()).block(Duration.ofSeconds(3)); Mono.from(c2.close()).block(Duration.ofSeconds(3));
        Thread.sleep(100);
        System.out.println("K physical open after release: raw1=" + Mono.from(raw1.validate(ValidationDepth.LOCAL)).block() + " raw2=" + Mono.from(raw2.validate(ValidationDepth.LOCAL)).block() + " " + metrics(pool));
        try { Mono.from(pool.create()).block(Duration.ofSeconds(2)); System.out.println("K create after dispose: got connection"); } catch (Throwable t) { System.out.println("K create after dispose: " + t.getClass().getSimpleName()); }
        System.exit(0);
    }


    /** L: warmup() called concurrently with acquires and releases; allocated must never exceed maxSize and must equal idle + acquired once quiet. */
    static void warmupRace(int threads, int per) throws Exception {
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(4).minIdle(3).maxIdleTime(Duration.ofMillis(20)).backgroundEvictionInterval(Duration.ofMillis(7)).maxAcquireTime(Duration.ofSeconds(20)).build());
        var maxSeen = new AtomicInteger(); var errs = new AtomicInteger();
        run(threads, () -> {
            for (int i = 0; i < per; i++) {
                try {
                    if ((i & 3) == 0) Mono.from(pool.warmup()).block();
                    var c = Mono.from(pool.create()).block();
                    maxSeen.accumulateAndGet(pool.getMetrics().get().allocatedSize(), Math::max);
                    Mono.from(c.close()).block();
                } catch (Throwable t) { errs.incrementAndGet(); if (errs.get() < 3) System.out.println("L err " + t); }
            }
        });
        Thread.sleep(500);
        var m = pool.getMetrics().get();
        System.out.println("L maxAllocatedSeen=" + maxSeen + " errs=" + errs + " " + metrics(pool) + " consistent=" + (m.allocatedSize() == m.idleSize() + m.acquiredSize()));
        System.exit(0);
    }

    /** F: close() subscribed twice (a retained Mono), preRelease must run once per acquisition. */
    static void doubleClose() throws Exception {
        var pre = new AtomicInteger();
        var pool = new ConnectionPool(ConnectionPoolConfiguration.builder(h2()).maxSize(1).preRelease(c -> { pre.incrementAndGet(); return Mono.empty(); }).build());
        var c1 = Mono.from(pool.create()).block();
        Mono<Void> close = Mono.from(c1.close());
        close.block();
        var c2 = Mono.from(pool.create()).block();   // a second borrower now owns the same underlying connection
        System.out.println("F same underlying=" + (under(c1) == under(c2)) + " preRelease before second subscribe=" + pre);
        close.block();                                // second subscription of the retained close()
        System.out.println("F preRelease after second subscribe=" + pre + " (borrower 2 still holds its connection)");
        pool.dispose();
    }
}
