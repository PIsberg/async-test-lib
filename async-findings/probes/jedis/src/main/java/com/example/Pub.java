package com.example;

import com.github.fppt.jedismock.RedisServer;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import redis.clients.jedis.*;

/**
 * JedisPubSub driven from several threads. Usage: java com.example.Pub [mode] [threads] [per].
 * mode "spin": a watcher thread waits for isSubscribed() with a plain loop (field is not volatile).
 * mode "conc": several threads call subscribe(channel) on one live JedisPubSub at once.
 */
public class Pub {
    public static void main(String[] a) throws Exception {
        String mode = a.length > 0 ? a[0] : "conc";
        int threads = a.length > 1 ? Integer.parseInt(a[1]) : 8, per = a.length > 2 ? Integer.parseInt(a[2]) : 50;
        RedisServer s = RedisServer.newRedisServer().start();
        try { if (mode.equals("spin")) spin(s); else conc(s, threads, per); } finally { s.stop(); }
        System.exit(0);
    }

    static boolean locked = Boolean.getBoolean("locked");
    static void conc(RedisServer s, int threads, int per) throws Exception {
        var subs = new ConcurrentHashMap<String, Integer>(); var err = new CopyOnWriteArrayList<Throwable>(); var first = new CountDownLatch(1);
        var sub = new JedisPubSub() {
            @Override public void onSubscribe(String c, int n) { subs.put(c, n); first.countDown(); }
        };
        var subscriber = new Thread(() -> { try (Jedis j = new Jedis(s.getHost(), s.getBindPort())) { j.subscribe(sub, "base"); } catch (Throwable t) { err.add(t); } });
        subscriber.start(); first.await();
        var ex = Executors.newFixedThreadPool(threads); var bar = new CyclicBarrier(threads); var fs = new ArrayList<Future<?>>();
        for (int t = 0; t < threads; t++) { final int id = t; fs.add(ex.submit(() -> { bar.await(); for (int i = 0; i < per; i++) { if (locked) synchronized (sub) { sub.subscribe("ch" + id + "_" + i); } else sub.subscribe("ch" + id + "_" + i); } return null; })); }
        int thrown = 0; for (var f : fs) try { f.get(60, TimeUnit.SECONDS); } catch (Throwable t) { thrown++; err.add(t); }
        long end = System.currentTimeMillis() + 5000; int want = threads * per + 1;
        while (subs.size() < want && System.currentTimeMillis() < end) Thread.sleep(20);
        Set<String> server;
        try (Jedis j = new Jedis(s.getHost(), s.getBindPort())) { server = new HashSet<>(j.pubsubChannels()); }
        System.out.println("conc locked=" + locked + ": callbacks=" + subs.size() + " expected=" + want + " serverChannels=" + server.size() + " senderExceptions=" + thrown + " subscriberErrors=" + err.size() + (err.isEmpty() ? "" : " first=" + err.get(0)));
        ex.shutdownNow();
        try { sub.unsubscribe(); } catch (Throwable t) { System.out.println("unsubscribe: " + t); }
        subscriber.join(5000); System.out.println("subscriberAlive=" + subscriber.isAlive());
    }

    static volatile long spun;
    static boolean fresh(JedisPubSub p) { return p.isSubscribed(); }
    static void spin(RedisServer s) throws Exception {
        for (int round = 0; round < 6; round++) {
            var sub = new JedisPubSub() { };
            var th = new Thread(() -> { try (Jedis j = new Jedis(s.getHost(), s.getBindPort())) { j.subscribe(sub, "c"); } catch (Throwable t) { } });
            // warm: JIT compile the reader loop on an unsubscribed instance so the field read is hoisted
            long n = 0; for (long i = 0; i < 300_000_000L && !sub.isSubscribed(); i++) n++;
            th.start();
            long start = System.nanoTime(); long i = 0;
            // bounded spin: a read of a non-volatile field may be hoisted out of this loop
            while (!sub.isSubscribed() && i < 1_000_000_000L) i++;
            boolean ok = sub.isSubscribed(); spun = i;
            System.out.println("round " + round + ": isSubscribed=" + ok + " iterations=" + i + " ms=" + (System.nanoTime() - start) / 1_000_000);
            if (ok) sub.unsubscribe(); else { th.interrupt(); Thread.sleep(200); System.out.println("saw stale false for the whole bound; fresh read from a cold call site: " + fresh(sub)); }
            th.join(3000);
        }
    }
}
