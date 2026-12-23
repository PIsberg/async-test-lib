package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight threads add one to a versioned balance (retrying a refused commit), look accounts up and
 * sometimes evict one from the second level cache. Every successful commit must be in the row, and at
 * the end every find must match its row. -Dprobe.level2=false turns the second level cache off (the control).
 */
class Level2CacheProbeTest {
    static final int ACCOUNTS = 4;
    static Shop shop;
    static final List<Long> ids = new ArrayList<>();
    static final AtomicInteger committed = new AtomicInteger(), gaveUp = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        shop = new Shop("probe", Boolean.parseBoolean(System.getProperty("probe.level2", "true")), false);
        for (int i = 0; i < ACCOUNTS; i++) ids.add(shop.create(Account.class));
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 300000)
    void incrementFindAndEvict() {
        long id = ids.get(ThreadLocalRandom.current().nextInt(ACCOUNTS));
        for (int attempt = 0; ; attempt++) {
            if (attempt == 100) {
                gaveUp.incrementAndGet();
                break;
            }
            if (shop.increment(Account.class, id)) {
                committed.incrementAndGet();
                break;
            }
        }
        long other = ids.get(ThreadLocalRandom.current().nextInt(ACCOUNTS));
        if (shop.factory.getCache() != null) shop.factory.getCache().evict(Account.class, other);   // null with the cache off
        for (int i = 0; i < 3; i++) shop.find(Account.class, other);
    }

    @AfterAll
    static void verify() throws Exception {
        int rows = 0, stale = 0;
        for (long id : ids) {
            int row = shop.row(Account.class, id);
            rows += row;
            if (shop.find(Account.class, id) != row) stale++;
        }
        String out = "PROBE datanucleus committed=" + committed + " sumOfRows=" + rows + " lostCommits=" + (committed.get() - rows)
                + " readsWithVersionNotBalancePlus1=" + shop.inconsistent + " staleAtEnd=" + stale + " gaveUp=" + gaveUp;
        System.out.println(out);
        assertEquals(committed.get(), rows, out);
        assertEquals(0, shop.inconsistent.get(), out);
        assertEquals(0, stale, out);
    }
}
