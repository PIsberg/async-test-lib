package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.ebean.CacheMode;
import io.ebean.Database;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Eight threads work on one {@code @Cache} account per round: one updates it, one clears the bean
 * cache (as expiry or size trimming would), six read it. Once everything has stopped, what
 * {@code find} returns must equal the row, for every account.
 */
class BeanCacheProbeTest {
    static Database db;
    static final AtomicInteger bodies = new AtomicInteger();
    static volatile int accounts;

    @BeforeAll
    static void start() throws Exception {
        db = StaleCache.open("probe");
        for (long id = 1; id <= 300; id++) db.save(new CachedAccount(id));
        Thread.sleep(2000);
        db.cacheManager().clear(CachedAccount.class);
    }

    @AsyncTest(threads = 8, invocations = 300, detectAll = true, timeoutMs = 300000)
    void readWhileUpdating() {
        int body = bodies.getAndIncrement();
        long id = body / 8 + 1;
        accounts = (int) Math.max(accounts, id);
        switch (body % 8) {
            case 0 -> {
                for (int i = 0; i < 5; i++) {
                    CachedAccount account = db.find(CachedAccount.class).setBeanCacheMode(CacheMode.OFF).setId(id).findOne();
                    account.setBalance(account.getBalance() + 1);
                    db.save(account);
                }
            }
            case 1 -> {
                for (int i = 0; i < 200; i++) {
                    db.cacheManager().clear(CachedAccount.class);
                    java.util.concurrent.locks.LockSupport.parkNanos(50_000);
                }
            }
            default -> {
                for (int i = 0; i < 200; i++) db.find(CachedAccount.class, id);
            }
        }
    }

    @AfterAll
    static void verify() throws Exception {
        Thread.sleep(3000);
        int stale = 0;
        for (long id = 1; id <= accounts; id++) {
            CachedAccount seen = db.find(CachedAccount.class, id);
            long row = db.sqlQuery("select balance from cached_account where id = ?").setParameter(id).findOne().getLong("balance");
            if (seen.getBalance() != row) stale++;
        }
        System.out.println("PROBE ebean accounts=" + accounts + " staleAfterWritesStopped=" + stale);
        assertEquals(0, stale, "accounts whose cached value differs from the row");
    }
}
