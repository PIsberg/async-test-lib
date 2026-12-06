package com.example;

import com.github.fppt.jedismock.RedisServer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import redis.clients.jedis.*;
import redis.clients.jedis.params.SetParams;

/** Agent-free scenarios against jedis-mock. Usage: java com.example.Plain [threads] [per]. */
public class Plain {
    static int T = 8, N = 500;
    public static void main(String[] a) throws Exception {
        if (a.length > 0) T = Integer.parseInt(a[0]);
        if (a.length > 1) N = Integer.parseInt(a[1]);
        RedisServer s = RedisServer.newRedisServer().start();
        try {
            poolIncr(s); poolOwnKeys(s); pipeline(s); transactions(s); watchCas(s); pubsub(s); brokenReturn(s); poolSize(s); unified(s);
        } finally { s.stop(); }
        System.exit(0);
    }
    static void run(String name, Callable<String> c) { try { System.out.println(name + ": " + c.call()); } catch (Throwable t) { System.out.println(name + ": EXC " + t); } }
    static void par(int threads, ThrowingInt body) throws Exception {
        var ex = Executors.newFixedThreadPool(threads); var bar = new CyclicBarrier(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { final int id = t; fs.add(ex.submit(() -> { bar.await(); body.run(id); return null; })); }
        try { for (var f : fs) f.get(120, TimeUnit.SECONDS); } finally { ex.shutdownNow(); }
    }
    interface ThrowingInt { void run(int id) throws Exception; }

    static void poolIncr(RedisServer s) { run("poolIncr", () -> {
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            par(T, id -> { for (int i = 0; i < N; i++) try (Jedis j = pool.getResource()) { j.incr("ctr"); } });
            try (Jedis j = pool.getResource()) { return "expected " + (T * N) + " got " + j.get("ctr") + " active=" + pool.getNumActive() + " idle=" + pool.getNumIdle(); }
        } }); }

    static void poolOwnKeys(RedisServer s) { run("poolOwnKeys", () -> {
        var wrong = new AtomicInteger();
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            par(T, id -> { for (int i = 0; i < N; i++) try (Jedis j = pool.getResource()) { String k = "k" + id + "_" + i, v = "v" + id + "_" + i; j.set(k, v); if (!v.equals(j.get(k))) wrong.incrementAndGet(); } });
            return "wrong=" + wrong + " active=" + pool.getNumActive();
        } }); }

    static void pipeline(RedisServer s) { run("pipeline", () -> {
        var wrong = new AtomicInteger();
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            par(T, id -> { for (int i = 0; i < N / 5; i++) try (Jedis j = pool.getResource()) {
                Pipeline p = j.pipelined(); List<Response<String>> rs = new ArrayList<>();
                for (int k = 0; k < 20; k++) p.set("p" + id + "_" + k, "x" + id + "_" + i + "_" + k);
                for (int k = 0; k < 20; k++) rs.add(p.get("p" + id + "_" + k));
                p.sync();
                for (int k = 0; k < 20; k++) if (!("x" + id + "_" + i + "_" + k).equals(rs.get(k).get())) wrong.incrementAndGet();
            } });
            return "wrong=" + wrong;
        } }); }

    static void transactions(RedisServer s) { run("multiExec", () -> {
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            var wrong = new AtomicInteger();
            par(T, id -> { for (int i = 0; i < N / 5; i++) try (Jedis j = pool.getResource()) {
                Transaction t = j.multi(); t.incr("tx"); t.incr("tx2"); var r = t.get("tx"); t.exec();
                if (r.get() == null) wrong.incrementAndGet(); } });
            try (Jedis j = pool.getResource()) { return "tx=" + j.get("tx") + " tx2=" + j.get("tx2") + " expected=" + (T * (N / 5)) + " wrong=" + wrong; }
        } }); }

    static void watchCas(RedisServer s) { run("watchCas", () -> {
        var committed = new AtomicInteger(); var retries = new AtomicInteger();
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            try (Jedis j = pool.getResource()) { j.set("w", "0"); }
            par(T, id -> { for (int i = 0; i < N / 10; i++) while (true) try (Jedis j = pool.getResource()) {
                j.watch("w"); int v = Integer.parseInt(j.get("w")); Transaction t = j.multi(); t.set("w", Integer.toString(v + 1));
                var res = t.exec(); if (res != null) { committed.incrementAndGet(); break; } retries.incrementAndGet(); } });
            try (Jedis j = pool.getResource()) { return "w=" + j.get("w") + " committed=" + committed + " retries=" + retries; }
        } }); }

    static void pubsub(RedisServer s) { run("pubsub", () -> {
        var got = new CopyOnWriteArrayList<String>(); var subscribed = new CountDownLatch(1);
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            var sub = new JedisPubSub() {
                public void onMessage(String c, String m) { got.add(m); }
                public void onSubscribe(String c, int n) { subscribed.countDown(); } };
            var th = new Thread(() -> { try (Jedis j = pool.getResource()) { j.subscribe(sub, "ch"); } });
            th.start(); subscribed.await();
            par(T, id -> { try (Jedis j = pool.getResource()) { for (int i = 0; i < N / 5; i++) j.publish("ch", id + ":" + i); } });
            long end = System.currentTimeMillis() + 10000; while (got.size() < T * (N / 5) && System.currentTimeMillis() < end) Thread.sleep(20);
            sub.unsubscribe(); th.join(5000);
            return "received=" + got.size() + " expected=" + (T * (N / 5)) + " subThreadAlive=" + th.isAlive() + " subscribed=" + sub.isSubscribed();
        } }); }

    /** A connection broken mid-command must not go back to the pool as usable. */
    static void brokenReturn(RedisServer s) { run("brokenReturn", () -> {
        try (var pool = new JedisPool(s.getHost(), s.getBindPort())) {
            Jedis j = pool.getResource(); j.set("a", "1");
            try { j.getConnection().disconnect(); } catch (Throwable ignore) {}
            try { j.get("a"); } catch (Throwable t) { }
            j.close();
            try (Jedis k = pool.getResource()) { return "next borrow ok: " + k.get("a") + " broken=" + k.isBroken(); } catch (Throwable t) { return "next borrow failed: " + t; }
        } }); }

    static void poolSize(RedisServer s) { run("poolSizeLimit", () -> {
        var cfg = new JedisPoolConfig(); cfg.setMaxTotal(3); cfg.setMaxWait(java.time.Duration.ofSeconds(30));
        var maxSeen = new AtomicInteger(); var cur = new AtomicInteger();
        try (var pool = new JedisPool(cfg, s.getHost(), s.getBindPort())) {
            par(T, id -> { for (int i = 0; i < N / 5; i++) try (Jedis j = pool.getResource()) { int c = cur.incrementAndGet(); maxSeen.accumulateAndGet(c, Math::max); j.ping(); cur.decrementAndGet(); } });
            return "maxConcurrentBorrowers=" + maxSeen + " (limit 3) active=" + pool.getNumActive() + " created=" + pool.getNumIdle();
        } }); }

    static void unified(RedisServer s) { run("unifiedJedis", () -> {
        var wrong = new AtomicInteger();
        try (var u = RedisClient.builder().hostAndPort(s.getHost(), s.getBindPort()).build()) {
            par(T, id -> { for (int i = 0; i < N; i++) { String k = "u" + id + "_" + i; u.set(k, k); if (!k.equals(u.get(k))) wrong.incrementAndGet(); u.incr("uctr"); } });
            return "wrong=" + wrong + " uctr=" + u.get("uctr") + " expected=" + (T * N);
        } }); }
}
