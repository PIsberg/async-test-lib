package com.example;

import io.ebean.CacheMode;
import io.ebean.Database;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * One reader misses the bean cache, loads the account and is held just after loading it, while a
 * writer updates the account and commits. No race, no async-test-lib; needs the Ebean agent.
 *
 * Arguments: "overlap", or "no-overlap" (control: the reader is not held).
 */
public class SlowRead {
    public static void main(String[] args) throws Exception {
        boolean overlap = args[0].equals("overlap");
        Database db = StaleCache.open("slow");
        db.save(new CachedAccount(1));
        Thread.sleep(500);
        db.cacheManager().clear(CachedAccount.class);
        CountDownLatch loaded = new CountDownLatch(1), written = new CountDownLatch(1);
        CachedAccount.onLoad = () -> {
            if (overlap && Thread.currentThread().getName().equals("reader")) {
                loaded.countDown();
                try {
                    written.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            }
        };
        Thread reader = new Thread(() -> db.find(CachedAccount.class, 1L), "reader");
        reader.start();
        if (overlap) System.out.println("RESULT readerHeldAfterLoad=" + loaded.await(10, TimeUnit.SECONDS) + " readerStillRunning=" + reader.isAlive());
        else reader.join();
        CachedAccount fresh = db.find(CachedAccount.class).setBeanCacheMode(CacheMode.OFF).setId(1L).findOne();
        fresh.setBalance(100);
        db.save(fresh);
        written.countDown();
        reader.join();
        for (int seconds : new int[] {0, 2, 10}) {
            Thread.sleep(seconds * 1000L);
            CachedAccount seen = db.find(CachedAccount.class, 1L);
            long row = db.sqlQuery("select balance from cached_account where id = 1").findOne().getLong("balance");
            System.out.println("RESULT " + args[0] + " after+" + seconds + "s find=" + seen.getBalance() + " row=" + row);
        }
        CachedAccount stale = db.find(CachedAccount.class, 1L);
        stale.setBalance(stale.getBalance() + 1);
        try {
            db.save(stale);
            System.out.println("RESULT " + args[0] + " updateOfFoundBean=saved");
        } catch (Exception e) {
            System.out.println("RESULT " + args[0] + " updateOfFoundBean=" + e.getClass().getSimpleName()
                    + " thenFind=" + db.find(CachedAccount.class, 1L).getBalance());
        }
        System.exit(0);
    }
}
