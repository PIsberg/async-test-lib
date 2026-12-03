package com.example;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Threads add one to fresh accounts' balances, each attempt in a new entity manager, then everything
 * stops and each account's find is compared with its row. No async-test-lib, no agent.
 *
 * Arguments: writers, readers (threads that only find the account), "versioned" or "plain" (no
 * version attribute), then "cached" (second level cache, DataNucleus's default), "uncached", or
 * "evicting" (cached, with one more thread evicting the account from the cache while the writers run),
 * or "gc" (cached, nothing calls evict; one more thread requests garbage collections, so with
 * -XX:SoftRefLRUPolicyMSPerMB=0 soft references should be cleared on each collection). "evicting-commit-only"
 * is "evicting" with datanucleus.cache.level2.updateMode=commit-only.
 * First prints whether find is answered from the second level cache: a row changed over JDBC.
 */
public class StaleCache {
    public static void main(String[] args) throws Exception {
        int writers = Integer.parseInt(args[0]), readers = Integer.parseInt(args[1]);
        Class<? extends Balance> type = args[2].equals("plain") ? PlainAccount.class : Account.class;
        Shop shop = new Shop("stale", !args[3].equals("uncached"), args[3].endsWith("-commit-only"));
        long probe = shop.create(type);
        shop.find(type, probe);
        shop.change(type, probe, 41);
        String served = " findAfterRowChangedBehindTheCache=" + shop.find(type, probe) + " (row 41)";
        if (args[3].equals("gc")) {
            System.gc();
            Thread.sleep(200);
            served += " findAfterGc=" + shop.find(type, probe);
        }
        int accounts = 200, stale = 0, unwritable = 0;
        AtomicInteger commits = new AtomicInteger(), refused = new AtomicInteger();
        long rows = 0, firstId = -1;
        String later = "";
        for (int n = 0; n < accounts; n++) {
            long id = shop.create(type);
            AtomicBoolean stop = new AtomicBoolean();
            Thread[] writing = new Thread[writers], reading = new Thread[readers];
            for (int w = 0; w < writers; w++) {
                writing[w] = new Thread(() -> {
                    for (int i = 0; i < 20; i++) {
                        if (shop.increment(type, id)) commits.incrementAndGet();
                        else refused.incrementAndGet();
                    }
                });
            }
            for (int r = 0; r < readers; r++) {
                reading[r] = new Thread(() -> {
                    while (!stop.get()) shop.find(type, id);
                });
                reading[r].start();
            }
            Thread evicting = new Thread(() -> {
                while (!stop.get()) {
                    shop.factory.getCache().evict(type, id);
                    Thread.onSpinWait();
                }
            });
            Thread collecting = new Thread(() -> {
                while (!stop.get()) {
                    System.gc();
                    java.util.concurrent.locks.LockSupport.parkNanos(2_000_000);
                }
            });
            if (args[3].startsWith("evicting")) evicting.start();
            if (args[3].equals("gc")) collecting.start();
            for (Thread t : writing) t.start();
            for (Thread t : writing) t.join();
            stop.set(true);
            for (Thread t : reading) t.join();
            evicting.join();
            collecting.join();
            int row = shop.row(type, id), cached = shop.find(type, id);
            rows += row;
            if (cached != row) {
                if (stale++ == 0) {
                    firstId = id;
                    Thread.sleep(5000);
                    later = " first: row=" + row + " find=" + cached + " findAfter5s=" + shop.find(type, id);
                }
                int ok = 0;
                for (int i = 0; i < 20; i++) if (shop.increment(type, id)) ok++;
                if (ok == 0) unwritable++;
            }
        }
        System.out.println("RESULT " + (Boolean.getBoolean("probe.postgres") ? "postgres " : "h2 ") + String.join(" ", args) + " accounts=" + accounts
                + " commits=" + commits + " sumOfRows=" + rows + " refused=" + refused + " staleAtEnd=" + stale
                + " ofThoseNoneOf20RetriesCommitted=" + unwritable + " lastRefusal=" + shop.lastRefusal + " readsWithVersionNotBalancePlus1=" + shop.inconsistent + " lastSuchRead=" + shop.lastInconsistent + served + later);
        System.exit(0);
    }
}
