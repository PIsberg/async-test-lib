package com.example;

import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import net.openhft.chronicle.map.ChronicleMap;
import org.junit.jupiter.api.*;
import se.deversity.asynctest.AsyncTest;

/** Two instances over one persisted file (as two processes would), shared counters, then close and reopen. */
class PersistTest {
    static File f;
    static ChronicleMap<Long, Long> a, b;
    static final AtomicLong ops = new AtomicLong();

    static ChronicleMap<Long, Long> open() throws Exception {
        return ChronicleMap.of(Long.class, Long.class).entries(1024).createPersistedTo(f);
    }

    @BeforeAll
    static void init() throws Exception {
        f = File.createTempFile("cmp", ".dat"); f.delete(); f.deleteOnExit();
        a = open(); b = open();
        for (long k = 0; k < 32; k++) a.put(k, 0L);
    }

    @AsyncTest(threads = 8, invocations = 3000, detectAll = true, timeoutMs = 250_000, useVirtualThreads = false)
    void bothInstances() {
        long k = ThreadLocalRandom.current().nextInt(32);
        var m = (Thread.currentThread().threadId() & 1) == 0 ? a : b;
        m.compute(k, (kk, v) -> v + 1);
        ops.incrementAndGet();
    }

    @AfterAll
    static void check() throws Exception {
        long sa = a.values().stream().mapToLong(x -> x).sum(), sb = b.values().stream().mapToLong(x -> x).sum();
        a.close(); b.close();
        try (var c = open()) {
            System.out.println("RESULT persist ops=" + ops + " viaA=" + sa + " viaB=" + sb + " reopened=" + c.values().stream().mapToLong(x -> x).sum() + " size=" + c.size());
        }
        f.delete();
    }
}
