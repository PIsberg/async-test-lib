package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.ebean.CacheMode;
import io.ebean.Database;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;
import se.deversity.asynctest.AsyncTestContext;

/**
 * One {@code @Cache} account per round, the shape of plain StaleCache: one thread loads it with the cache off, adds
 * one and saves, five times; one clears the bean cache meanwhile (as expiry or size trimming would); four find it by
 * id until the writer is done. After the round, find must return what the row holds. Ebean 19.6.0 stores the bean a
 * find loaded without comparing versions, and a commit that finds no cache entry leaves nothing behind, so a find
 * that loaded before the writer's last commit and stores after it keeps the old balance cached. The window is
 * narrow (StaleCache: 3 to 17 of 2000 accounts; this test, released together from the barrier, 86 of 2000). Focused form of BeanCacheProbeTest,
 * which did not catch this.
 */
class StaleBeanCacheProbeTest {
    static final int THREADS = 6, ROUNDS = 2000;
    static final java.util.Map<Long, Boolean> done = new java.util.concurrent.ConcurrentHashMap<>();
    static Database db;
    static final AtomicInteger bodies = new AtomicInteger(), rounds = new AtomicInteger(), staleRounds = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        db = StaleCache.open("stalebean");
        for (long id = 1; id <= ROUNDS; id++) db.save(new CachedAccount(id));
        Thread.sleep(2000);
        db.cacheManager().clear(CachedAccount.class);
    }

    @AsyncTest(threads = THREADS, invocations = ROUNDS, timeoutMs = 1_800_000)
    void findWhileUpdating() {
        int n = bodies.getAndIncrement();
        long id = n / THREADS + 1;
        switch (n % THREADS) {
            case 0 -> {
                for (int i = 0; i < 5; i++) {
                    CachedAccount account = db.find(CachedAccount.class).setBeanCacheMode(CacheMode.OFF).setId(id).findOne();
                    account.setBalance(account.getBalance() + 1);
                    db.save(account);
                }
                done.put(id, true);
            }
            case 1 -> {
                while (!done.containsKey(id)) {
                    db.cacheManager().clear(CachedAccount.class);
                    LockSupport.parkNanos(50_000);
                }
            }
            default -> {
                while (!done.containsKey(id)) db.find(CachedAccount.class, id);
            }
        }
        AsyncTestContext.rendezvous();   // the round's save has committed and every find has returned
        if (n % THREADS == 0) {
            long cached = db.find(CachedAccount.class, id).getBalance();
            long row = db.sqlQuery("select balance from cached_account where id = ?").setParameter(id).findOne().getLong("balance");
            rounds.incrementAndGet();
            if (cached != row) staleRounds.incrementAndGet();
        }
    }

    @AfterAll
    static void findReturnsTheRow() {
        System.out.println("RESULT rounds=" + rounds + " roundsEndingWithAnOldBalanceCached=" + staleRounds);
        assertEquals(0, staleRounds.get(), "rounds after which find returned a balance the row no longer held");
    }
}
