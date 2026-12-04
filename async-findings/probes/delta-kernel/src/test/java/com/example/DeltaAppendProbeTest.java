package com.example;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.delta.kernel.engine.Engine;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Concurrent blind appends to one table on the local filesystem. Needs Linux (Hadoop needs winutils on Windows). */
class DeltaAppendProbeTest {
    static String path;
    static Engine engine;
    static final Set<String> committed = ConcurrentHashMap.newKeySet();
    static final AtomicInteger failed = new AtomicInteger();

    @BeforeAll
    static void create() throws Exception {
        path = Tables.create();
        engine = Tables.engine();
    }

    @AsyncTest(threads = 4, invocations = 25, timeoutMs = 600_000)
    void append() {
        String file = "part-" + java.util.UUID.randomUUID() + ".parquet";
        try {
            Tables.append(engine, path, file);
            committed.add(file);
        } catch (Exception e) {
            failed.incrementAndGet();
        }
    }

    @AfterAll
    static void everyReportedCommitIsReadable() throws Exception {
        System.out.println("commitsReported=" + committed.size() + " failed=" + failed.get());
        Set<String> files = Tables.files(path);
        long missing = committed.stream().filter(f -> !files.contains(f)).count();
        System.out.println("filesInTable=" + files.size() + " reportedButMissing=" + missing);
        assertTrue(missing == 0, missing + " reported commits missing");
    }
}
