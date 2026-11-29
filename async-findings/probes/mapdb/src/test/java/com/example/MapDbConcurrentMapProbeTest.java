package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mapdb.DB;
import org.mapdb.DBMaker;
import org.mapdb.Serializer;
import se.deversity.asynctest.AsyncTest;

/** Invariants on MapDB's HTreeMap and BTreeMap (both ConcurrentMap): one putIfAbsent winner per key; merge increments all land. */
class MapDbConcurrentMapProbeTest {
    private DB db;
    private ConcurrentMap<Integer, Integer> htree;
    private ConcurrentMap<Integer, Integer> btree;
    private final AtomicInteger hWinners = new AtomicInteger();
    private final AtomicInteger bWinners = new AtomicInteger();
    private final AtomicInteger merges = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    @BeforeEach
    void setUp() {
        db = DBMaker.memoryDB().make();
        htree = db.hashMap("h", Serializer.INTEGER, Serializer.INTEGER).createOrOpen();
        btree = db.treeMap("b", Serializer.INTEGER, Serializer.INTEGER).createOrOpen();
    }

    @AfterEach
    void tearDown() {
        int hSize = htree.size();
        int bSize = 0;
        int sum = 0;
        for (var e : btree.entrySet()) {
            if (e.getKey() < 1000) {
                bSize++;
            } else {
                sum += e.getValue();
            }
        }
        db.close();
        assertEquals(0, errors.get(), "calls that threw");
        assertEquals(hWinners.get(), hSize, "HTreeMap putIfAbsent winners vs size");
        assertEquals(bWinners.get(), bSize, "BTreeMap putIfAbsent winners vs size");
        assertEquals(merges.get(), sum, "BTreeMap merge increments landed");
    }

    @AsyncTest(threads = 6, invocations = 300, detectAll = true, timeoutMs = 300_000)
    void mapsStayConsistent() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        try {
            int k = r.nextInt(128);
            if (htree.putIfAbsent(k, k) == null) hWinners.incrementAndGet();
            int b = r.nextInt(128);
            if (btree.putIfAbsent(b, b) == null) bWinners.incrementAndGet();
            btree.merge(1000 + r.nextInt(4), 1, Integer::sum);
            merges.incrementAndGet();
        } catch (RuntimeException e) {
            errors.incrementAndGet();
            e.printStackTrace();
        }
    }
}
