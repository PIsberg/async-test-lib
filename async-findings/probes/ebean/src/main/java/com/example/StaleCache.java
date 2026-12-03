package com.example;

import io.ebean.CacheMode;
import io.ebean.Database;
import io.ebean.datasource.DataSourceBuilder;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import jakarta.persistence.OptimisticLockException;

/**
 * One writer increments an account while readers fetch it. After everyone has stopped, the account
 * read the ordinary way must equal the row. No async-test-lib; needs the Ebean enhancement agent.
 *
 * Arguments: "cached" (entity with {@code @Cache}), "evicted" (the same, with another thread clearing
 * the bean cache while the writer works, as expiry or size trimming would) or "plain" (control).
 */
public class StaleCache {
    public static Database open(String name) {
        Database db = Database.builder().name(name)
                .dataSourceBuilder(DataSourceBuilder.create().url("jdbc:h2:mem:" + name + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000").username("sa").password(""))
                .addClass(CachedAccount.class).addClass(PlainAccount.class)
                .add(new io.ebean.event.BeanPostLoad() {
                    @Override
                    public boolean isRegisterFor(Class<?> cls) {
                        return cls == CachedAccount.class;
                    }

                    @Override
                    public void postLoad(Object bean) {
                        CachedAccount.onLoad.run();
                    }
                }).defaultDatabase(true).register(true).build();
        for (String table : new String[] {"cached_account", "plain_account"})
            db.sqlUpdate("create table " + table + " (id bigint primary key, balance bigint not null, version bigint not null)").execute();
        return db;
    }

    public static void main(String[] args) throws Exception {
        boolean evicting = args[0].equals("evicted"), cached = evicting || args[0].equals("cached");
        Class<?> type = cached ? CachedAccount.class : PlainAccount.class;
        Database db = open("stale");
        int trials = 2000, stale = 0, refusedLater = 0;
        long staleReadsByWriter = 0;
        for (long id = 1; id <= trials; id++) {
            long key = id;
            db.save(cached ? new CachedAccount(key) : new PlainAccount(key));
            db.cacheManager().clear(type);
            AtomicInteger writing = new AtomicInteger(1);
            Thread[] readers = new Thread[4];
            for (int r = 0; r < readers.length; r++) {
                readers[r] = new Thread(() -> {
                    while (writing.get() == 1) db.find(type, key);
                });
                readers[r].start();
            }
            AtomicLong behind = new AtomicLong();
            Thread writer = new Thread(() -> {
                for (int i = 1; i <= 5; i++) {
                    Object bean = db.find(type).setBeanCacheMode(CacheMode.OFF).setId(key).findOne();
                    if (bean instanceof CachedAccount a) a.setBalance(a.getBalance() + 1);
                    else ((PlainAccount) bean).setBalance(((PlainAccount) bean).getBalance() + 1);
                    db.save(bean);
                    if (balance(db.find(type, key)) < i) behind.incrementAndGet();
                }
            });
            Thread evictor = new Thread(() -> {
                while (evicting && writing.get() == 1) {
                    db.cacheManager().clear(type);
                    java.util.concurrent.locks.LockSupport.parkNanos(50_000);
                }
            });
            evictor.start();
            writer.start();
            writer.join();
            writing.set(0);
            for (Thread reader : readers) reader.join();
            evictor.join();
            staleReadsByWriter += behind.get();
            Thread.sleep(1);
            Object seen = db.find(type, key);
            long row = db.sqlQuery("select balance from " + (cached ? "cached_account" : "plain_account") + " where id = ?").setParameter(key).findOne().getLong("balance");
            if (balance(seen) != row) {
                stale++;
                if (seen instanceof CachedAccount a) {
                    a.setBalance(a.getBalance() + 100);
                    try {
                        db.save(a);
                    } catch (OptimisticLockException e) {
                        refusedLater++;
                    }
                }
            }
        }
        System.out.println("RESULT " + args[0] + " accounts=" + trials + " staleAfterWritesStopped=" + stale + " writerReadOlderThanOwnCommit=" + staleReadsByWriter
                + " updateFromStaleBeanRefused=" + refusedLater);
        System.exit(0);
    }

    static long balance(Object bean) {
        return bean instanceof CachedAccount a ? a.getBalance() : ((PlainAccount) bean).getBalance();
    }
}
