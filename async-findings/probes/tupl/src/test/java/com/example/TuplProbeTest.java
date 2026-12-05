package com.example;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.cojen.tupl.*;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.TestMethodOrder;
import se.deversity.asynctest.AsyncTest;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TuplProbeTest {
    static Database db;
    static Index own, undone, shared;
    static final AtomicInteger bodies = new AtomicInteger();
    static final ThreadLocal<Integer> me = ThreadLocal.withInitial(bodies::getAndIncrement);
    static final Map<Integer, Map<Integer, Integer>> expected = new ConcurrentHashMap<>();
    static final LongAdder refused = new LongAdder();

    @BeforeAll
    static void open() throws Exception {
        Path dir = Files.createTempDirectory("tuplprobe");
        db = Database.open(Accounts.config(dir.resolve("db").toFile(), DurabilityMode.NO_FLUSH));
        own = db.openIndex("own");
        undone = db.openIndex("undone");
        Accounts.create(db);
        shared = db.openIndex("accounts");
    }

    @AfterAll
    static void close() throws Exception {
        db.close();
    }

    /** Control: transfers between shared accounts, all committed or refused by a lock timeout; the total must stand. */
    @Order(1)
    @AsyncTest(threads = 8, invocations = 200, timeoutMs = 120_000, useVirtualThreads = false)
    void committedTransfers() throws Exception {
        Transaction txn = db.newTransaction();
        try {
            Accounts.transfer(shared, txn);
            txn.commit();
        } catch (LockFailureException e) {
            refused.increment();
        } finally {
            txn.reset();
        }
    }

    /** Every thread has its own keys; a rolled back transaction must leave the large value in place. */
    @Order(2)
    @AsyncTest(threads = 4, invocations = 5, timeoutMs = 60_000, useVirtualThreads = false)
    void rolledBackDeleteOfALargeValue() throws Exception {
        byte[] key = ("own-" + Thread.currentThread().threadId() + "-" + System.nanoTime()).getBytes();
        byte[] large = Undo.value(35_315);
        undone.store(null, key, large);
        Transaction txn = db.newTransaction();
        undone.store(txn, key, new byte[57]);
        undone.delete(txn, key);
        txn.reset();
        assertArrayEquals(large, undone.load(null, key));
    }

    /** Every thread has its own 40 keys and stores random sizes, 30 percent of the transactions rolled back. */
    @Order(3)
    @AsyncTest(threads = 8, invocations = 3000, timeoutMs = 240_000, useVirtualThreads = false)
    void ownKeysWithRollbacks() throws Exception {
        var r = ThreadLocalRandom.current();
        int thread = me.get();
        var mine = expected.computeIfAbsent(thread, t -> new HashMap<>());
        for (int n = 0; n < 5; n++) {
            var changed = new HashMap<Integer, Integer>();
            Transaction txn = db.newTransaction();
            for (int i = r.nextInt(3); i >= 0; i--) {
                int k = r.nextInt(40), length = 1 + r.nextInt(r.nextInt(100) < 30 ? 40_000 : 1500);
                own.store(txn, Undo.key(thread, k), Undo.value(length));
                changed.put(k, length);
            }
            if (r.nextInt(100) >= 30) {
                txn.commit();
                mine.putAll(changed);
            }
            txn.reset();
            for (int k : changed.keySet()) {
                byte[] found = own.load(null, Undo.key(thread, k));
                Integer length = mine.get(k);
                assertEquals(length == null ? null : Arrays.toString(Arrays.copyOf(Undo.value(length), 8)) + length,
                        found == null ? null : Arrays.toString(Arrays.copyOf(found, 8)) + found.length);
            }
        }
    }
}
