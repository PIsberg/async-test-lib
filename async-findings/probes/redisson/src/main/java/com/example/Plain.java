package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.github.fppt.jedismock.RedisServer;
import org.redisson.Redisson;
import org.redisson.api.*;
import org.redisson.config.Config;

/**
 * N threads race a shared RLock around a critical section that increments a plain (non-atomic)
 * counter, and separately race an RSemaphore(permits) the same way allowing up to permits inside.
 */
public final class Plain {
    public static void main(String[] args) throws Exception {
        int n = Integer.parseInt(args[0]), rounds = Integer.parseInt(args[1]);
        RedisServer server = RedisServer.newRedisServer().start();
        Config cfg = new Config();
        cfg.useSingleServer().setAddress("redis://" + server.getHost() + ":" + server.getBindPort());
        RedissonClient client = Redisson.create(cfg);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            int lockRaced = 0, lockOverlap = 0, lockBadCount = 0, lockErrors = 0;
            int semOverExceeded = 0, semErrors = 0;
            int fencedStale = 0;
            for (int i = 0; i < rounds; i++) {
                // 1. mutual exclusion under RLock
                RLock lock = client.getLock("lock" + i);
                int[] plain = {0};
                AtomicInteger inCritical = new AtomicInteger();
                AtomicInteger overlapSeen = new AtomicInteger();
                AtomicInteger errs = new AtomicInteger();
                CyclicBarrier gate = new CyclicBarrier(n);
                List<Future<?>> f = new ArrayList<>();
                for (int t = 0; t < n; t++) {
                    f.add(pool.submit(() -> {
                        try {
                            gate.await();
                            lock.lock();
                            try {
                                if (inCritical.incrementAndGet() > 1) overlapSeen.incrementAndGet();
                                int v = plain[0];
                                Thread.onSpinWait();
                                plain[0] = v + 1;
                                inCritical.decrementAndGet();
                            } finally {
                                lock.unlock();
                            }
                        } catch (Throwable e) {
                            errs.incrementAndGet();
                        }
                    }));
                }
                for (var x : f) x.get(30, TimeUnit.SECONDS);
                if (overlapSeen.get() > 0) lockOverlap++;
                if (plain[0] != n - errs.get()) lockBadCount++;
                lockErrors += errs.get();
                lockRaced++;

                // 2. RSemaphore(2): never more than 2 holders inside at once
                RSemaphore sem = client.getSemaphore("sem" + i);
                sem.trySetPermits(2);
                AtomicInteger inside = new AtomicInteger();
                AtomicInteger maxInside = new AtomicInteger();
                AtomicInteger semErrs = new AtomicInteger();
                CyclicBarrier gate2 = new CyclicBarrier(n);
                List<Future<?>> f2 = new ArrayList<>();
                for (int t = 0; t < n; t++) {
                    f2.add(pool.submit(() -> {
                        try {
                            gate2.await();
                            sem.acquire();
                            try {
                                int now = inside.incrementAndGet();
                                maxInside.updateAndGet(m -> Math.max(m, now));
                                Thread.sleep(5);
                                inside.decrementAndGet();
                            } finally {
                                sem.release();
                            }
                        } catch (Throwable e) {
                            semErrs.incrementAndGet();
                        }
                    }));
                }
                for (var x : f2) x.get(30, TimeUnit.SECONDS);
                if (maxInside.get() > 2) semOverExceeded++;
                semErrors += semErrs.get();
            }
            System.out.println("RESULT writers=" + n + " rounds=" + rounds
                    + " lockOverlapSeen=" + lockOverlap + " lockPlainCounterWrong=" + lockBadCount + " lockErrors=" + lockErrors
                    + " semOverTwoInsideAtOnce=" + semOverExceeded + " semErrors=" + semErrors);
        } finally {
            pool.shutdown();
            client.shutdown();
            server.stop();
        }
    }
}
