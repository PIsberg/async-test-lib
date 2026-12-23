package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.cayenne.Cayenne;
import org.apache.cayenne.PersistentObject;
import org.apache.cayenne.ObjectContext;
import org.apache.cayenne.access.OptimisticLockException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * The same test as for 4.2.3, on 5.0-RC1 (CAY-3047). Eight threads add one to an optimistically locked balance (retrying on a lock failure), look other
 * accounts up by primary key, and insert accounts. No increment may be lost, a lookup after a
 * thread's own commit must not show an older balance, and at the end every lookup must match the row.
 */
class SnapshotCacheProbeTest {
    static final int ACCOUNTS = 16;
    static Shop shop;
    static final List<Long> ids = new ArrayList<>();
    static final AtomicInteger committed = new AtomicInteger(), lockFailures = new AtomicInteger(),
            olderThanOwnCommit = new AtomicInteger(), gaveUp = new AtomicInteger(), inserted = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        shop = new Shop("probe");
        for (int i = 0; i < ACCOUNTS; i++) ids.add(shop.create(0));
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 300000)
    void incrementAndRead() {
        long id = ids.get(ThreadLocalRandom.current().nextInt(ACCOUNTS));
        for (int attempt = 0; ; attempt++) {
            if (attempt == 200) {
                gaveUp.incrementAndGet();
                break;
            }
            ObjectContext context = shop.runtime.newContext();
            PersistentObject account = (PersistentObject) Cayenne.objectForPK(context, "Account", id);
            int next = Shop.balance(account) + 1;
            account.writeProperty("balance", next);
            try {
                context.commitChanges();
                committed.incrementAndGet();
                if (shop.find(id) < next) olderThanOwnCommit.incrementAndGet();
                break;
            } catch (OptimisticLockException e) {
                lockFailures.incrementAndGet();
                context.rollbackChanges();
            }
        }
        for (int i = 0; i < 4; i++) shop.find(ids.get(ThreadLocalRandom.current().nextInt(ACCOUNTS)));
        shop.create(7);
        inserted.incrementAndGet();
    }

    @AfterAll
    static void verify() throws Exception {
        int rows = 0, stale = 0;
        for (long id : ids) {
            int row = shop.row(id);
            rows += row;
            if (shop.find(id) != row) stale++;
        }
        String out = "PROBE cayenne committed=" + committed + " sumOfRows=" + rows + " lockFailures=" + lockFailures + " gaveUp=" + gaveUp
                + " lookupsOlderThanOwnCommit=" + olderThanOwnCommit + " staleAtEnd=" + stale + " inserted=" + inserted;
        System.out.println(out);
        assertEquals(committed.get(), rows, out);
        assertEquals(0, stale, out);
        assertEquals(0, olderThanOwnCommit.get(), out);
        assertEquals(0, gaveUp.get(), out);
    }
}
