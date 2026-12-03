package com.example;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.cayenne.Cayenne;
import org.apache.cayenne.ObjectContext;
import org.apache.cayenne.access.OptimisticLockException;
import org.apache.cayenne.query.ObjectSelect;

/**
 * Threads add one to fresh accounts' balances, each attempt in a new context, then everything stops
 * and each account's lookup by primary key is compared with its row. No async-test-lib, no agent.
 *
 * Arguments: writers, readers (threads that only look the account up), then "cached" (shared snapshot
 * cache, the default), "unshared" (control: shared cache off), "nolock" (the entity without optimistic
 * locking, Cayenne's default) or "nolock-unshared". -Dprobe.postgres=true runs on PostgreSQL.
 */
public class StaleSnapshot {
    public static void main(String[] args) throws Exception {
        int writers = Integer.parseInt(args[0]), readers = Integer.parseInt(args[1]);
        Shop shop = new Shop("stale", "cayenne-" + (args[2].equals("cached") ? "shop" : args[2]) + ".xml");
        int accounts = 200, stale = 0, unwritable = 0, firstStaleCached = -1, firstStaleRow = -1;
        AtomicInteger commits = new AtomicInteger(), lockFailures = new AtomicInteger();
        long rows = 0, firstId = -1;
        for (int n = 0; n < accounts; n++) {
            long id = shop.create(0);
            AtomicBoolean stop = new AtomicBoolean();
            Thread[] writing = new Thread[writers], reading = new Thread[readers];
            for (int w = 0; w < writers; w++) {
                writing[w] = new Thread(() -> {
                    for (int i = 0; i < 20; i++) {
                        if (increment(shop, id)) commits.incrementAndGet();
                        else lockFailures.incrementAndGet();
                    }
                });
            }
            for (int r = 0; r < readers; r++) {
                reading[r] = new Thread(() -> {
                    while (!stop.get()) shop.find(id);
                });
                reading[r].start();
            }
            for (Thread t : writing) t.start();
            for (Thread t : writing) t.join();
            stop.set(true);
            for (Thread t : reading) t.join();
            int row = shop.row(id), cached = shop.find(id);
            rows += row;
            if (cached != row) {
                if (stale++ == 0) {
                    firstId = id;
                    firstStaleCached = cached;
                    firstStaleRow = row;
                }
                int ok = 0;
                for (int i = 0; i < 20; i++) if (increment(shop, id)) ok++;
                if (ok == 0) unwritable++;
            }
        }
        String later = "";
        if (firstId >= 0) {
            Thread.sleep(5000);
            ObjectContext context = shop.runtime.newContext();
            later = " first: row=" + firstStaleRow + " lookup=" + firstStaleCached + " lookupAfter5s=" + shop.find(firstId);
            int queried = Shop.balance(ObjectSelect.query(Account.class).where(Account.ID.eq(firstId)).selectOne(context));
            later += " afterASelectQuery: query=" + queried + " lookup=" + shop.find(firstId);
        }
        System.out.println("RESULT " + (Boolean.getBoolean("probe.postgres") ? "postgres " : "h2 ") + String.join(" ", args) + " accounts=" + accounts + " commits=" + commits + " sumOfRows=" + rows
                + " lockFailures=" + lockFailures + " staleAtEnd=" + stale + " ofThoseNoneOf20RetriesCommitted=" + unwritable + later);
        System.exit(0);
    }

    static boolean increment(Shop shop, long id) {
        ObjectContext context = shop.runtime.newContext();
        Account account = (Account) Cayenne.objectForPK(context, "Account", id);
        account.writeProperty("balance", Shop.balance(account) + 1);
        try {
            context.commitChanges();
            return true;
        } catch (OptimisticLockException e) {
            context.rollbackChanges();
            return false;
        }
    }
}
