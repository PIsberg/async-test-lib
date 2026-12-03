package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Files;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import jetbrains.exodus.bindings.IntegerBinding;
import jetbrains.exodus.bindings.StringBinding;
import jetbrains.exodus.env.Environment;
import jetbrains.exodus.env.Environments;
import jetbrains.exodus.env.Store;
import jetbrains.exodus.env.StoreConfig;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/**
 * Serializable transactions on one environment: increments retried on conflict are all applied, a
 * record written together with them is always found, and a reader sees the two in step. The
 * environment is closed and reopened at the end and says the same.
 */
class XodusProbeTest {
    static String dir;
    static Environment env;
    static Store counters;
    static Store rows;

    @BeforeAll
    static void start() throws Exception {
        dir = Files.createTempDirectory("xodus-probe").toString();
        open();
        env.executeInTransaction(t -> counters.put(t, StringBinding.stringToEntry("total"), IntegerBinding.intToEntry(0)));
    }

    static void open() {
        env = Environments.newInstance(dir);
        env.executeInTransaction(t -> {
            counters = env.openStore("counters", StoreConfig.WITHOUT_DUPLICATES, t);
            rows = env.openStore("rows", StoreConfig.WITHOUT_DUPLICATES, t);
        });
    }

    @AfterAll
    static void stop() {
        env.close();
    }

    final AtomicInteger bodies = new AtomicInteger();
    final AtomicInteger torn = new AtomicInteger();
    final Map<String, AtomicInteger> failures = new ConcurrentHashMap<>();

    @AfterEach
    void check() {
        int[] before = read();
        env.close();
        open();
        int[] after = read();
        System.out.println("PROBE bodies=" + bodies + " writes=" + bodies.get() * 5 + " total=" + before[0] + " rows=" + before[1]
                + " afterReopen=" + after[0] + "/" + after[1] + " tornReads=" + torn + " failures=" + failures);
        assertEquals(bodies.get() * 5, before[0], "an increment was lost");
        assertEquals(before[0], before[1], "rows and counter differ");
        assertEquals(before[0], after[0], "reopening changed the counter");
        assertEquals(0, torn.get(), "a reader saw half a transaction");
        assertEquals(Map.of().toString(), failures.toString());
    }

    static int[] read() {
        return env.computeInReadonlyTransaction(t -> new int[] {
                IntegerBinding.entryToInt(counters.get(t, StringBinding.stringToEntry("total"))), (int) rows.count(t)});
    }

    @AsyncTest(threads = 8, invocations = 100, detectAll = true, timeoutMs = 600_000)
    void body() {
        int n = bodies.getAndIncrement();
        try {
            for (int i = 0; i < 5; i++) {
                String key = n + "-" + i;
                env.executeInTransaction(t -> {
                    int v = IntegerBinding.entryToInt(counters.get(t, StringBinding.stringToEntry("total")));
                    counters.put(t, StringBinding.stringToEntry("total"), IntegerBinding.intToEntry(v + 1));
                    rows.put(t, StringBinding.stringToEntry(key), IntegerBinding.intToEntry(v + 1));
                });
                int[] seen = read();
                if (seen[0] != seen[1]) torn.incrementAndGet();
            }
        } catch (Throwable t) {
            if (failures.computeIfAbsent(t.getClass().getSimpleName(), k -> new AtomicInteger()).incrementAndGet() < 3) t.printStackTrace(System.out);
        }
    }
}
