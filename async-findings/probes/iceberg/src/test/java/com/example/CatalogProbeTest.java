package com.example;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.iceberg.Table;
import org.apache.iceberg.catalog.TableIdentifier;
import org.apache.iceberg.jdbc.JdbcCatalog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import se.deversity.asynctest.AsyncTest;

/** Six callers per round each append one file to the same table at once; every append must land exactly once. */
class CatalogProbeTest {
    static JdbcCatalog catalog;
    static final AtomicInteger turn = new AtomicInteger();
    static final ConcurrentHashMap<Integer, TableIdentifier> tables = new ConcurrentHashMap<>();
    static final ConcurrentHashMap<Integer, AtomicInteger> appended = new ConcurrentHashMap<>();

    @BeforeAll
    static void open() {
        catalog = Lake.catalog("jdbc:h2:mem:cp" + System.nanoTime() + ";DB_CLOSE_DELAY=-1", "sa", "mem:/wh" + System.nanoTime());
    }

    @AsyncTest(threads = 6, invocations = 100, detectAll = true, timeoutMs = 120_000)
    void sixCallersAppendToOneTable() {
        int n = turn.getAndIncrement();
        int round = n / 6;
        TableIdentifier id = tables.computeIfAbsent(round, r -> Lake.create(catalog, "t" + r, 100));
        catalog.loadTable(id).newFastAppend().appendFile(Lake.file("f" + round + "-" + n)).commit();
        appended.computeIfAbsent(round, r -> new AtomicInteger()).incrementAndGet();
    }

    @AfterAll
    static void everyCommitLanded() {
        for (Map.Entry<Integer, TableIdentifier> e : tables.entrySet()) {
            List<String> files = Lake.files(catalog.loadTable(e.getValue()));
            int expected = appended.get(e.getKey()).get();
            assertEquals(expected, files.size(),
                    "table " + e.getKey() + ": " + expected + " commits acknowledged but " + files.size() + " files present");
        }
    }
}
