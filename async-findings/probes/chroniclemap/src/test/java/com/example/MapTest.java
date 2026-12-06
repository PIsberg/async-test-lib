package com.example;

import java.io.File;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.map.ChronicleMap;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Concurrent semantics of Chronicle Map: compute/merge counters, putIfAbsent winners, replace CAS, variable-size values, entry locks. */
@TestMethodOrder(MethodOrderer.MethodName.class)
class MapTest {
    static final int KEYS = 64;
    static ChronicleMap<Long, Long> counters;
    static ChronicleMap<Long, Long> merged;
    static ChronicleMap<Long, Long> cas;
    static ChronicleMap<Long, Long> once;
    static ChronicleMap<Long, String> var;
    static ChronicleMap<Long, Long> locked;
    static final AtomicLong computeOps = new AtomicLong(), mergeOps = new AtomicLong(), casOps = new AtomicLong(), lockOps = new AtomicLong();
    static final AtomicLong onceWins = new AtomicLong(), varBad = new AtomicLong(), varOps = new AtomicLong();

    static ChronicleMap<Long, Long> mk() { return mk(4096); }
    static ChronicleMap<Long, Long> mk(int n) { return ChronicleMap.of(Long.class, Long.class).entries(n).create(); }

    @BeforeAll
    static void open() {
        counters = mk(); merged = mk(); cas = mk(); once = mk(400_000); locked = mk();
        var = ChronicleMap.of(Long.class, String.class).entries(4096).averageValueSize(64).create();
        for (long k = 0; k < KEYS; k++) { counters.put(k, 0L); merged.put(k, 0L); cas.put(k, 0L); locked.put(k, 0L); }
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void a_compute() {
        long k = ThreadLocalRandom.current().nextInt(KEYS);
        counters.compute(k, (kk, v) -> v + 1);
        computeOps.incrementAndGet();
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void b_merge() {
        long k = ThreadLocalRandom.current().nextInt(KEYS);
        merged.merge(k, 1L, Long::sum);
        mergeOps.incrementAndGet();
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void c_replaceCas() {
        long k = ThreadLocalRandom.current().nextInt(KEYS);
        while (true) {
            Long old = cas.get(k);
            if (cas.replace(k, old, old + 1)) break;
        }
        casOps.incrementAndGet();
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void d_putIfAbsent() {
        long k = ThreadLocalRandom.current().nextInt(100_000);
        if (once.putIfAbsent(k, 1L) == null) onceWins.incrementAndGet();
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void e_variableSize() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        long k = r.nextInt(KEYS);
        int len = 1 + r.nextInt(300);
        char c = (char) ('a' + (int) (k % 26));
        String v = String.valueOf(c).repeat(len);
        if (r.nextBoolean()) var.put(k, v);
        else var.compute(k, (kk, old) -> v);
        String g = var.get(k);
        varOps.incrementAndGet();
        if (g != null) for (int i = 0; i < g.length(); i++) if (g.charAt(i) != c) { varBad.incrementAndGet(); break; }
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void f_entryLock() {
        long k = ThreadLocalRandom.current().nextInt(KEYS);
        try (var ctx = locked.queryContext(k)) {
            ctx.writeLock().lock();
            var e = ctx.entry();
            long cur = e == null ? 0 : e.value().get();
            if (e == null) ctx.insert(ctx.absentEntry(), ctx.wrapValueAsData(cur + 1));
            else ctx.replaceValue(e, ctx.wrapValueAsData(cur + 1));
        }
        lockOps.incrementAndGet();
    }

    @AfterAll
    static void check() {
        System.out.println("RESULT compute ops=" + computeOps + " sum=" + counters.values().stream().mapToLong(x -> x).sum());
        System.out.println("RESULT merge ops=" + mergeOps + " sum=" + merged.values().stream().mapToLong(x -> x).sum());
        System.out.println("RESULT cas ops=" + casOps + " sum=" + cas.values().stream().mapToLong(x -> x).sum());
        System.out.println("RESULT putIfAbsent wins=" + onceWins + " size=" + once.size());
        System.out.println("RESULT var ops=" + varOps + " torn=" + varBad);
        System.out.println("RESULT entryLock ops=" + lockOps + " sum=" + locked.values().stream().mapToLong(x -> x).sum());
        counters.close(); merged.close(); cas.close(); once.close(); var.close(); locked.close();
    }
}
