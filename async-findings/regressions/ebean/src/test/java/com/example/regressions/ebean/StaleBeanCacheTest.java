package com.example.regressions.ebean;

// caught-by #1903: INVARIANT

import io.ebean.CacheMode;
import io.ebean.Database;
import io.ebean.datasource.DataSourceBuilder;
import io.ebean.event.BeanPostLoad;
import jakarta.persistence.OptimisticLockException;
import org.junit.jupiter.api.Test;
import se.deversity.asynctest.AsyncTestContext;
import se.deversity.asynctest.AsyncTestRunner;

import java.util.concurrent.atomic.AtomicInteger;

import static com.example.regressions.ebean.Runs.causeChain;
import static com.example.regressions.ebean.Runs.config;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ebean 19.6.0: a {@code find} that misses the L2 bean cache, loads a row and stores it after another
 * transaction has updated that row and committed leaves the old row in the cache. Later finds
 * return it, and saving the bean they return is refused with {@code OptimisticLockException}
 * (async-findings report 63, #1903). Cause, from the report: {@code DefaultOrmQueryEngine.findId}
 * stores with {@code beanCachePutDirect}, which overwrites without comparing versions, while the
 * update after a commit ({@code cacheBeanUpdate}) does nothing when there is no entry yet.
 *
 * <p>Two workers per round, one account per round with balance 0, ordered by rendezvous as the
 * report's {@code SlowRead} orders its threads. The reader finds the account after a cache miss and
 * is held in a {@code BeanPostLoad}, after loading and before the cache put, while the writer sets
 * the balance to 100 and commits. Both checks run in every round, so neither test passes without
 * the overlap: the reader loaded balance 0, and the writer's commit succeeded. The invariant: once
 * every writer has stopped, {@code find} returns the committed balance of 100, and adding 1 to the
 * bean it returns saves. The twin runs the same rounds on the same entity without {@code @Cache},
 * the report's control, and every update saves.
 */
class StaleBeanCacheTest {

    private static final int ROUNDS = 5;
    private static final ThreadLocal<Boolean> HELD = ThreadLocal.withInitial(() -> false);

    private static Database open(String name) {
        Database db = Database.builder().name(name)
                .dataSourceBuilder(DataSourceBuilder.create()
                        .url("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000").username("sa").password(""))
                .addClass(CachedAccount.class).addClass(PlainAccount.class)
                .add(new BeanPostLoad() {
                    @Override
                    public boolean isRegisterFor(Class<?> type) {
                        return type == CachedAccount.class || type == PlainAccount.class;
                    }

                    @Override
                    public void postLoad(Object bean) {
                        if (HELD.get()) {
                            HELD.set(false);
                            AsyncTestContext.rendezvous(); // the reader has loaded the row
                            AsyncTestContext.rendezvous(); // the writer has committed balance 100
                        }
                    }
                }).defaultDatabase(true).register(true).build(); // shutdown() looks the default up
        for (String table : new String[] {"cached_account", "plain_account"}) {
            db.sqlUpdate("create table " + table + " (id bigint primary key, balance bigint not null, version bigint not null)").execute();
        }
        return db;
    }

    /** Runs the rounds on a database {@link #open} built; the caller shuts it down. */
    private static void run(Database db, Class<? extends Account> type) throws Throwable {
        String table = type == CachedAccount.class ? "cached_account" : "plain_account";
        AtomicInteger bodies = new AtomicInteger();
        AtomicInteger saved = new AtomicInteger();
        AsyncTestRunner.run(config(2, ROUNDS).timeoutMs(60_000).build(), () -> {
            int body = bodies.getAndIncrement();
            boolean writer = body % 2 == 0;
            long id = body / 2 + 1;
            if (writer) {
                db.save(type == CachedAccount.class ? new CachedAccount(id) : new PlainAccount(id));
                db.cacheManager().clear(type); // the reader's find misses, as after expiry or trimming
            }
            AsyncTestContext.rendezvous(); // the account exists with balance 0 and is not cached
            if (writer) {
                AsyncTestContext.rendezvous(); // the reader is held after loading the row
                Account fresh = db.find(type).setBeanCacheMode(CacheMode.OFF).setId(id).findOne();
                fresh.setBalance(100);
                db.save(fresh);
                AsyncTestContext.rendezvous(); // committed; the reader stores what it loaded
            } else {
                HELD.set(true);
                long loaded = db.find(type, id).getBalance();
                if (loaded != 0) {
                    throw new AssertionError("the reader did not load before the commit in round " + id + ": balance " + loaded);
                }
            }
            AsyncTestContext.rendezvous(); // every writer has stopped
            if (writer) {
                Account seen = db.find(type, id);
                long found = seen.getBalance();
                seen.setBalance(found + 1);
                try {
                    db.save(seen);
                } catch (OptimisticLockException refused) {
                    throw new AssertionError("find returned balance " + found + " after the commit of 100 in round " + id
                            + ", and saving it was refused; the row holds " + row(db, table, id), refused);
                }
                long row = row(db, table, id);
                if (row != 101) {
                    throw new AssertionError("the update from find left the row at " + row + " in round " + id);
                }
                saved.incrementAndGet();
            }
        });
        assertEquals(ROUNDS, saved.get(), "rounds whose update of the found account saved");
    }

    private static long row(Database db, String table, long id) {
        return db.sqlQuery("select balance from " + table + " where id = ?").setParameter(id).findOne().getLong("balance");
    }

    @Test
    void aCacheMissThatOverlapsACommitLeavesTheOldRowCachedAndLaterUpdatesAreRefused() {
        Database db = open("bean-cache-on");
        Throwable thrown;
        try {
            thrown = assertThrows(Throwable.class, () -> run(db, CachedAccount.class));
        } finally {
            db.shutdown();
        }
        String chain = causeChain(thrown);
        assertTrue(chain.contains("find returned balance 0 after the commit of 100"), chain);
        assertTrue(chain.contains("the row holds 100"), chain);
        assertTrue(chain.contains("OptimisticLockException"), chain);
    }

    @Test
    void withoutTheBeanCacheTheSameOverlapLeavesFindAndUpdateCorrect() throws Throwable {
        Database db = open("bean-cache-off");
        try {
            run(db, PlainAccount.class);
        } finally {
            db.shutdown();
        }
    }
}
