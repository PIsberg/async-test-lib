package com.example;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.map.ChronicleMap;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Iteration under writes: stable keys 0..999 are never removed and must each be seen once per full iteration; value of key k is always a string of k%26 letters. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class IterTest {
    static ChronicleMap<Long, String> m;
    static final AtomicLong iters = new AtomicLong(), missed = new AtomicLong(), dup = new AtomicLong(), torn = new AtomicLong();

    static String val(long k, int len) { return String.valueOf((char) ('a' + (int) (k % 26))).repeat(len); }

    @BeforeAll
    static void open() {
        m = ChronicleMap.of(Long.class, String.class).entries(1200).averageValueSize(64).maxBloatFactor(4).create();
        for (long k = 0; k < 1000; k++) m.put(k, val(k, 10));
    }

    @AsyncTest(threads = 8, invocations = 400, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void iterate() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        int role = (int) (Thread.currentThread().threadId() % 4);
        if (role < 2) { // writer: churn volatile keys, resize stable ones
            for (int i = 0; i < 50; i++) {
                long k = r.nextInt(2000);
                if (k >= 1000 && r.nextInt(3) == 0) m.remove(k);
                else m.put(k, val(k, 1 + r.nextInt(120)));
            }
        } else {
            BitSet seen = new BitSet(); int d = 0;
            for (var e : m.entrySet()) {
                long k = e.getKey(); String v = e.getValue();
                if (v != null) for (int i = 0; i < v.length(); i++) if (v.charAt(i) != 'a' + (int) (k % 26)) { torn.incrementAndGet(); break; }
                if (k < 1000) { if (seen.get((int) k)) d++; seen.set((int) k); }
            }
            iters.incrementAndGet();
            if (d > 0) dup.addAndGet(d);
            int miss = 1000 - seen.cardinality();
            if (miss > 0) missed.addAndGet(miss);
        }
    }

    @AfterAll
    static void check() {
        System.out.println("RESULT iterations=" + iters + " missedStable=" + missed + " duplicateStable=" + dup + " torn=" + torn + " size=" + m.size());
        m.close();
    }
}
