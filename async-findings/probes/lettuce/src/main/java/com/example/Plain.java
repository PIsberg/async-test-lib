package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import com.github.fppt.jedismock.RedisServer;
import io.lettuce.core.*;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.async.RedisAsyncCommands;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.support.ConnectionPoolSupport;
import org.apache.commons.pool2.impl.GenericObjectPool;
import org.apache.commons.pool2.impl.GenericObjectPoolConfig;

/**
 * N threads race a shared RedisClient connection's sync INCR, N threads borrow a connection pool
 * concurrently and each runs its own INCR sequence undisturbed by others, and N threads fire
 * async SET+GET pairs concurrently and every future resolves with the value its own SET wrote.
 */
public final class Plain {
    public static void main(String[] args) throws Exception {
        int n = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        RedisServer server = RedisServer.newRedisServer().start();
        RedisClient client = RedisClient.create("redis://" + server.getHost() + ":" + server.getBindPort());
        ExecutorService pool = Executors.newFixedThreadPool(n);

        // 1. shared connection, sync INCR raced by N threads
        try (StatefulRedisConnection<String, String> conn = client.connect()) {
            RedisCommands<String, String> cmd = conn.sync();
            cmd.set("ctr", "0");
            int errors = 0;
            for (int i = 0; i < rounds; i++) {
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> fs = new ArrayList<>();
                AtomicInteger errs = new AtomicInteger();
                for (int t = 0; t < n; t++) {
                    fs.add(pool.submit(() -> {
                        try {
                            gate.await();
                            cmd.incr("ctr");
                        } catch (Throwable e) {
                            errs.incrementAndGet();
                        }
                    }));
                }
                for (var f : fs) f.get(30, TimeUnit.SECONDS);
                errors += errs.get();
            }
            long finalVal = Long.parseLong(cmd.get("ctr"));
            long expected = (long) n * rounds;
            System.out.println("RESULT sharedConnIncr writers=" + n + " rounds=" + rounds + " expected=" + expected
                    + " actual=" + finalVal + " lost=" + (expected - finalVal) + " errors=" + errors);
        }

        // 2. connection pool: each borrower's own INCR sequence on its own key must stay exact
        {
            GenericObjectPoolConfig<StatefulRedisConnection<String, String>> cfg = new GenericObjectPoolConfig<>();
            cfg.setMaxTotal(n);
            GenericObjectPool<StatefulRedisConnection<String, String>> connPool =
                    ConnectionPoolSupport.createGenericObjectPool(client::connect, cfg);
            AtomicInteger badCounters = new AtomicInteger();
            CyclicBarrier gate = new CyclicBarrier(n);
            List<Future<?>> fs = new ArrayList<>();
            for (int t = 0; t < n; t++) {
                final int tid = t;
                fs.add(pool.submit(() -> {
                    try {
                        gate.await();
                        try (var conn = connPool.borrowObject()) {
                            RedisCommands<String, String> c = conn.sync();
                            String key = "pk" + tid;
                            c.set(key, "0");
                            for (int i = 0; i < rounds; i++) c.incr(key);
                            long v = Long.parseLong(c.get(key));
                            if (v != rounds) badCounters.incrementAndGet();
                        }
                    } catch (Throwable ignored) {
                    }
                }));
            }
            for (var f : fs) f.get(30, TimeUnit.SECONDS);
            connPool.close();
            System.out.println("RESULT connectionPool borrowers=" + n + " rounds=" + rounds + " bordersWithWrongFinalCount=" + badCounters.get());
        }

        // 3. async: N threads each fire a SET then a GET on their own key through the async API;
        //    every GET future must resolve to the value its own SET wrote, never another thread's.
        try (StatefulRedisConnection<String, String> conn = client.connect()) {
            RedisAsyncCommands<String, String> acmd = conn.async();
            AtomicInteger mismatches = new AtomicInteger();
            for (int i = 0; i < rounds; i++) {
                final int r = i;
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> fs = new ArrayList<>();
                for (int t = 0; t < n; t++) {
                    final int tid = t;
                    fs.add(pool.submit(() -> {
                        try {
                            gate.await();
                            String key = "ak" + r + "-" + tid;
                            String val = "v" + r + "-" + tid;
                            acmd.set(key, val).get(10, TimeUnit.SECONDS);
                            String got = acmd.get(key).get(10, TimeUnit.SECONDS);
                            if (!val.equals(got)) mismatches.incrementAndGet();
                        } catch (Throwable ignored) {
                        }
                    }));
                }
                for (var f : fs) f.get(30, TimeUnit.SECONDS);
            }
            System.out.println("RESULT asyncSetGet writers=" + n + " rounds=" + rounds + " mismatches=" + mismatches.get());
        }

        pool.shutdown();
        client.shutdown();
        server.stop();
    }
}
