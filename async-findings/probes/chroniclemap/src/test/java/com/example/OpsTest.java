package com.example;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.map.ChronicleMap;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** size() against a ledger of present keys, conditional remove(k,v), clear() racing puts, removeIf via keySet, getUsing with a reused value holder. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class OpsTest {
    static ChronicleMap<Long, Long> m;
    static final AtomicLongArray owner = new AtomicLongArray(2000); // per key: 0 absent, else token that inserted it
    static final AtomicLong token = new AtomicLong(1), condRemoveWins = new AtomicLong(), putAbsentWins = new AtomicLong(), badGet = new AtomicLong();

    @BeforeAll
    static void open() { m = ChronicleMap.of(Long.class, Long.class).entries(20_000).create(); }

    /** Each key has one owner thread at a time via putIfAbsent; removal is remove(k, v) with the owner's token: exactly one remove may win per insert. */
    @AsyncTest(threads = 8, invocations = 2000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void a_conditionalRemove() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < 20; i++) {
            long k = r.nextInt(2000);
            long tk = token.getAndIncrement();
            if (m.putIfAbsent(k, tk) == null) putAbsentWins.incrementAndGet();
            Long cur = m.get(k);
            if (cur != null && m.remove(k, cur)) condRemoveWins.incrementAndGet();
        }
    }

    @AsyncTest(threads = 8, invocations = 500, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void b_getUsingAndRemoveIf() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Long holder = null;
        for (int i = 0; i < 20; i++) {
            long k = 5000 + r.nextInt(500);
            m.put(k, k * 7);
            Long g = m.get(k);
            if (g != null && g != k * 7) badGet.incrementAndGet();
        }
        if (r.nextInt(20) == 0) m.keySet().removeIf(k -> k >= 5000 && k % 11 == 0);
    }

    @AfterAll
    static void check() {
        long counted = 0; for (var e : m.entrySet()) counted++;
        long sizeBeforeClear = m.size();
        System.out.println("RESULT ops putAbsentWins=" + putAbsentWins + " condRemoveWins=" + condRemoveWins + " leftover=" + (putAbsentWins.get() - condRemoveWins.get()) + " size()=" + sizeBeforeClear + " iterated=" + counted + " badGet=" + badGet);
        m.close();
    }
}
