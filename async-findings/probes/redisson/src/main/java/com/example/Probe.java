package com.example;

import com.github.fppt.jedismock.RedisServer;
import org.redisson.Redisson;
import org.redisson.api.RAtomicLong;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;

public final class Probe {
    public static void main(String[] args) throws Exception {
        RedisServer server = RedisServer.newRedisServer().start();
        Config cfg = new Config();
        cfg.useSingleServer().setAddress("redis://" + server.getHost() + ":" + server.getBindPort());
        RedissonClient client = Redisson.create(cfg);
        try {
            RLock lock = client.getLock("l1");
            lock.lock();
            System.out.println("locked: " + lock.isLocked() + " heldByCurrentThread: " + lock.isHeldByCurrentThread());
            lock.unlock();
            System.out.println("after unlock: " + lock.isLocked());
            RAtomicLong counter = client.getAtomicLong("c1");
            counter.set(0);
            for (int i = 0; i < 5; i++) counter.incrementAndGet();
            System.out.println("counter: " + counter.get());
        } finally {
            client.shutdown();
            server.stop();
        }
    }
}
