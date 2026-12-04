package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import com.github.fppt.jedismock.RedisServer;
import org.redisson.Redisson;
import org.redisson.api.*;
import org.redisson.config.Config;

/**
 * A critical section that outlives the lock's lease. With an explicit leaseTime shorter than the
 * section, Redisson's own watchdog is disabled for that lock, so nothing renews it; with no
 * leaseTime the watchdog renews every lockWatchdogTimeout/3 and should prevent an overlap.
 */
public final class Lease {
    public static void main(String[] args) throws Exception {
        boolean explicitLease = args[0].equals("explicit");
        int rounds = Integer.parseInt(args[1]);
        RedisServer server = RedisServer.newRedisServer().start();
        Config cfg = new Config();
        cfg.useSingleServer().setAddress("redis://" + server.getHost() + ":" + server.getBindPort());
        if (!explicitLease) cfg.setLockWatchdogTimeout(300); // renew fast so the test stays short
        RedissonClient client = Redisson.create(cfg);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            int overlaps = 0;
            for (int i = 0; i < rounds; i++) {
                final int r = i;
                RLock lock = client.getLock("lease" + r);
                AtomicInteger inside = new AtomicInteger();
                AtomicInteger overlapSeen = new AtomicInteger();
                CountDownLatch firstHasLock = new CountDownLatch(1);
                Future<?> a = pool.submit(() -> {
                    if (explicitLease) lock.lock(200, TimeUnit.MILLISECONDS);
                    else lock.lock();
                    firstHasLock.countDown();
                    try {
                        if (inside.incrementAndGet() > 1) overlapSeen.incrementAndGet();
                        Thread.sleep(800); // outlives a 200ms explicit lease; watchdog renews a lock() lock
                        inside.decrementAndGet();
                    } catch (InterruptedException ignored) {
                    } finally {
                        try { lock.unlock(); } catch (Exception ignored) { }
                    }
                });
                firstHasLock.await();
                Thread.sleep(400); // past the explicit 200ms lease, inside the watchdog-renewed one
                Future<?> b = pool.submit(() -> {
                    RLock other = client.getLock("lease" + r);
                    try {
                        if (explicitLease ? other.tryLock(0, 500, TimeUnit.MILLISECONDS) : other.tryLock(0, TimeUnit.MILLISECONDS)) {
                            try {
                                if (inside.incrementAndGet() > 1) overlapSeen.incrementAndGet();
                                inside.decrementAndGet();
                            } finally {
                                other.unlock();
                            }
                        }
                    } catch (InterruptedException ignored) {
                    }
                });
                a.get(10, TimeUnit.SECONDS);
                b.get(10, TimeUnit.SECONDS);
                if (overlapSeen.get() > 0) overlaps++;
            }
            System.out.println("RESULT explicitLease=" + explicitLease + " rounds=" + rounds + " roundsWithBothThreadsInsideAtOnce=" + overlaps);
        } finally {
            pool.shutdown();
            client.shutdown();
            server.stop();
        }
    }
}
